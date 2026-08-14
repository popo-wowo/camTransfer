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
    private val arbiter: CameraMediaOperationArbiter,
    private val scheduler: CameraMediaScheduler,
    private val physicalCleanupOwner: PreparedCameraSessionOwnership?,
) {
    val catalogGateway: CatalogMediaGateway = scheduler.catalogGateway
    val galleryGateway: GalleryMediaGateway = scheduler.galleryGateway
    val downloadGateway: DownloadMediaGateway = scheduler.downloadGateway

    private val closeMutex = Mutex()
    private var closeResult: Result<PhysicalCleanupOutcome>? = null

    internal suspend fun acquireGalleryAccess(ownerID: String): CameraMediaAccess<GalleryMediaGateway> {
        val lease = arbiter.acquireGalleryShared(ownerID)
        return DefaultCameraMediaAccess(
            gateway = scheduler.admittedGalleryGateway(lease),
            admission = lease.kind,
            releaseAction = { arbiter.release(lease) },
        )
    }

    internal suspend fun acquireDownloadExclusiveAccess(
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaAccess<DownloadMediaGateway> {
        val lease = arbiter.acquireDownloadExclusive(ownerID, suspendAndJoin)
        return DefaultCameraMediaAccess(
            gateway = scheduler.admittedDownloadGateway(lease),
            admission = lease.kind,
            releaseAction = { arbiter.release(lease) },
        )
    }

    internal suspend fun acquireCatalogReplacementAccess(
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaAccess<CatalogMediaGateway> {
        val lease = arbiter.acquireCatalogReplacement(ownerID, suspendAndJoin)
        return DefaultCameraMediaAccess(
            gateway = scheduler.admittedCatalogGateway(lease),
            admission = lease.kind,
            releaseAction = { arbiter.release(lease) },
        )
    }

    suspend fun close(reason: String): PhysicalCleanupOutcome = closeMutex.withLock {
        val terminal = closeResult ?: runCatching {
            withContext(NonCancellable) {
                var operationsOutcome: PhysicalCleanupOutcome? = null
                var operationsFailure: Throwable? = null
                try {
                    arbiter.close()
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
            val arbiter = CameraMediaOperationArbiter(identity)
            val scheduler = CameraMediaScheduler(identity, capabilities, operations, arbiter)
            return ActiveCameraSession(identity, capabilities, arbiter, scheduler, physicalCleanupOwner = null)
        }

        internal suspend fun create(
            prepared: PreparedCameraSession,
            installProbe: ActiveSessionInstallProbe = ActiveSessionInstallProbe.None,
        ): ActiveCameraSession {
            val arbiter = CameraMediaOperationArbiter(prepared.identity)
            val scheduler = CameraMediaScheduler(
                prepared.identity,
                prepared.capabilities,
                prepared.operations,
                arbiter,
            )
            val ownership = prepared.transferOwnership()
            return try {
                installProbe.afterOwnershipTransfer()
                ActiveCameraSession(
                    identity = prepared.identity,
                    capabilities = prepared.capabilities,
                    arbiter = arbiter,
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

private class DefaultCameraMediaAccess<out G>(
    override val gateway: G,
    override val admission: CameraMediaAdmissionKind,
    private val releaseAction: suspend () -> Unit,
) : CameraMediaAccess<G> {
    private val releaseMutex = Mutex()
    private var released = false

    override suspend fun release() = releaseMutex.withLock {
        if (released) return@withLock
        released = true
        releaseAction()
    }
}
