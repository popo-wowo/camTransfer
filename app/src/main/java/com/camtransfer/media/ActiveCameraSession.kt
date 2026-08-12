package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.PreparedCameraSessionOwnership
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun interface ActiveSessionInstallProbe {
    fun afterOwnershipTransfer()

    companion object {
        val None = ActiveSessionInstallProbe { }
    }
}

class ActiveCameraSession private constructor(
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    private val scheduler: CameraMediaScheduler,
    private val physicalCleanupOwner: PreparedCameraSessionOwnership?,
) {
    val catalogGateway: CatalogMediaGateway = scheduler.catalogGateway
    val galleryGateway: GalleryMediaGateway = scheduler.galleryGateway
    val downloadGateway: DownloadMediaGateway = scheduler.downloadGateway

    private val closeMutex = Mutex()
    private var closeResult: Result<PhysicalCleanupOutcome>? = null

    suspend fun close(reason: String): PhysicalCleanupOutcome = closeMutex.withLock {
        val terminal = closeResult ?: runCatching {
            withContext(NonCancellable) {
                var operationsOutcome: PhysicalCleanupOutcome? = null
                var operationsFailure: Throwable? = null
                try {
                    operationsOutcome = scheduler.close(reason)
                } catch (failure: Throwable) {
                    operationsFailure = failure
                }
                try {
                    physicalCleanupOwner?.close(reason)
                } catch (cleanupFailure: Throwable) {
                    operationsFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
                }
                operationsFailure?.let { throw it }
                requireNotNull(operationsOutcome)
            }
        }.also { closeResult = it }
        terminal.getOrThrow()
    }

    companion object {
        internal fun create(
            identity: CameraSessionIdentity,
            capabilities: CameraMediaCapabilities,
            operations: CameraTransportOperations,
        ): ActiveCameraSession {
            val scheduler = CameraMediaScheduler(identity, capabilities, operations)
            return ActiveCameraSession(identity, capabilities, scheduler, physicalCleanupOwner = null)
        }

        internal suspend fun create(
            prepared: PreparedCameraSession,
            installProbe: ActiveSessionInstallProbe = ActiveSessionInstallProbe.None,
        ): ActiveCameraSession {
            val scheduler = CameraMediaScheduler(prepared.identity, prepared.capabilities, prepared.operations)
            val ownership = prepared.transferOwnership()
            return try {
                installProbe.afterOwnershipTransfer()
                ActiveCameraSession(
                    identity = prepared.identity,
                    capabilities = prepared.capabilities,
                    scheduler = scheduler,
                    physicalCleanupOwner = ownership,
                )
            } catch (failure: Throwable) {
                try {
                    withContext(NonCancellable) { ownership.close("active-session-install-failed") }
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
        }
    }
}
