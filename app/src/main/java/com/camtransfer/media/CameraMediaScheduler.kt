package com.camtransfer.media

import com.camtransfer.media.internal.CameraMediaCommandLane
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class CameraMediaCommandPriority(val rank: Int) {
    DOWNLOAD_EXCLUSIVE(0),
    CATALOG_MUTATION_EXCLUSIVE(1),
    EXPLICIT_PREVIEW(2),
    VISIBLE_HD_PREVIEW(3),
    VISIBLE_THUMBNAIL(4),
    OBJECT_DETAILS(5),
    SPECULATIVE_PREFETCH(6),
    KEEP_ALIVE(7),
}

internal class CameraMediaScheduler(
    private val identity: CameraSessionIdentity,
    private val capabilities: CameraMediaCapabilities,
    private val operations: CameraTransportOperations,
    private val arbiter: CameraMediaOperationArbiter,
    private val onTransportLost: suspend (CameraMediaTransportLoss) -> Unit = {},
) {
    private val lane = CameraMediaCommandLane()
    private val lifecycleMutex = Mutex()
    private val activeJobs = mutableSetOf<Job>()
    private var closed = false
    private val transportLossReported = AtomicBoolean(false)
    @Volatile
    private var transportTerminal = false

    fun admittedGalleryGateway(lease: CameraMediaLease): GalleryMediaGateway = object : GalleryMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.OBJECT_DETAILS,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
                operations.readObjectInfo(context, media)
            }
        }

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_THUMBNAIL,
                priority = CameraMediaCommandPriority.VISIBLE_THUMBNAIL,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
                operations.readThumbnail(context, media)
            }
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_PREVIEW,
                priority = CameraMediaCommandPriority.EXPLICIT_PREVIEW,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED))
                operations.readPreview(context, media)
            }
        }
    }

    fun admittedCatalogGateway(lease: CameraMediaLease): CatalogMediaGateway = object : CatalogMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity
        override val capabilities: CameraMediaCapabilities = this@CameraMediaScheduler.capabilities

        override suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot {
            require(query.identity.belongsTo(identity)) {
                "catalog query belongs to a stale camera session"
            }
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.CATALOG_REPLACEMENT))
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.QUERY_CATALOG,
                priority = CameraMediaCommandPriority.CATALOG_MUTATION_EXCLUSIVE,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.CATALOG_REPLACEMENT))
                operations.queryCatalog(context, query).also { snapshot ->
                    check(snapshot.identity == query.identity) {
                        "transport changed the CatalogRuntime-owned query identity"
                    }
                }
            }
        }
    }

    fun admittedDownloadGateway(lease: CameraMediaLease): DownloadMediaGateway = object : DownloadMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity
        override val capabilities: CameraMediaCapabilities = this@CameraMediaScheduler.capabilities

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
                operations.readObjectInfo(context, media)
            }
        }

        override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
            return runPhysicalCommand(
                CameraMediaCommandOperation.WRITE_ORIGINAL,
                CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
                operations.writeOriginal(context, media, sink)
            }
        }

        override suspend fun writeCompressed(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            check(capabilities.supportsCompressedDownload) {
                "active camera session does not support compressed download"
            }
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
            return runPhysicalCommand(
                CameraMediaCommandOperation.WRITE_COMPRESSED,
                CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
            ) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
                operations.writeCompressed(context, media, sink)
            }
        }
    }

    suspend fun close(reason: String): PhysicalCleanupOutcome {
        val jobs = lifecycleMutex.withLock {
            closed = true
            activeJobs.toList()
        }
        jobs.forEach(Job::cancel)
        withContext(NonCancellable) { jobs.joinAll() }
        return operations.close(reason)
    }

    suspend fun closeTransportBeforeJoiningCommands(reason: String): PhysicalCleanupOutcome {
        lifecycleMutex.withLock { closed = true }
        return operations.close(reason)
    }

    suspend fun cancelAndJoinTerminalCommands() {
        val jobs = lifecycleMutex.withLock { activeJobs.toList() }
        jobs.forEach(Job::cancel)
        withContext(NonCancellable) { jobs.joinAll() }
    }

    private suspend fun <T> runPhysicalCommand(
        operation: CameraMediaCommandOperation,
        priority: CameraMediaCommandPriority,
        block: suspend (CameraCommandContext) -> T,
    ): T {
        val job = checkNotNull(currentCoroutineContext()[Job]) {
            "camera media command requires a coroutine Job"
        }
        lifecycleMutex.withLock {
            check(!closed && !transportTerminal) { "camera media session is closed" }
            activeJobs += job
        }
        val context = CameraCommandContext(
            commandID = UUID.randomUUID(),
            session = identity,
            operation = operation,
        )
        return try {
            lane.run(priority) {
            try {
                block(context)
            } catch (error: CancellationException) {
                val cleanup = withContext(NonCancellable) {
                    operations.drainCancelledCommand(context)
                }
                check(cleanup == PhysicalCleanupOutcome.DRAINED || cleanup == PhysicalCleanupOutcome.CLOSED)
                throw error
            } catch (error: Throwable) {
                val causeKind = CameraMediaTransportFailurePolicy.causeKind(error)
                if (causeKind != null) {
                    transportTerminal = true
                    if (transportLossReported.compareAndSet(false, true)) {
                        try {
                            withContext(NonCancellable) {
                                onTransportLost(
                                    CameraMediaTransportLoss(
                                        identity = identity,
                                        operation = operation,
                                        causeKind = causeKind,
                                        commandID = context.commandID,
                                        cause = error,
                                    ),
                                )
                            }
                        } catch (notificationFailure: Throwable) {
                            error.addSuppressed(notificationFailure)
                        }
                    }
                }
                throw error
            }
            }
        } finally {
            lifecycleMutex.withLock { activeJobs -= job }
        }
    }

    private fun validateMediaReference(media: CameraMediaReference) {
        require(media.identity.cameraID == identity.cameraID) {
            "media camera identity does not match active session"
        }
        require(media.locator.sessionID == identity.sessionID) {
            "media locator belongs to a stale session"
        }
    }
}
