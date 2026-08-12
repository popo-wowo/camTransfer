package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.PreparedCameraSessionOwnership
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private var closeOutcome: PhysicalCleanupOutcome? = null

    suspend fun close(reason: String): PhysicalCleanupOutcome = closeMutex.withLock {
        closeOutcome ?: withContext(NonCancellable) {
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
            requireNotNull(operationsOutcome).also { closeOutcome = it }
        }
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

        internal fun create(prepared: PreparedCameraSession): ActiveCameraSession {
            val scheduler = CameraMediaScheduler(prepared.identity, prepared.capabilities, prepared.operations)
            return ActiveCameraSession(
                identity = prepared.identity,
                capabilities = prepared.capabilities,
                scheduler = scheduler,
                physicalCleanupOwner = prepared.transferOwnership(),
            )
        }
    }
}
