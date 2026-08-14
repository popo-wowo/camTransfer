package com.camtransfer.media

import com.camtransfer.media.internal.CameraMediaCommandLane
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
) {
    private val lane = CameraMediaCommandLane()
    private val admissionMutex = Mutex()
    private val downloadLeaseMutex = Mutex()
    private val galleryJobs = mutableSetOf<Job>()
    private val activeJobs = mutableSetOf<Job>()
    private var exclusiveRelease: CompletableDeferred<Unit>? = null
    private var closed = false

    val catalogGateway: CatalogMediaGateway = object : CatalogMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity
        override val capabilities: CameraMediaCapabilities = this@CameraMediaScheduler.capabilities

        override suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot {
            require(query.identity.cameraID == identity.cameraID) {
                "catalog query camera identity does not match active session"
            }
            require(query.identity.sessionID == identity.sessionID) {
                "catalog query session identity does not match active session"
            }
            return runGalleryCommand(
                operation = CameraMediaCommandOperation.QUERY_CATALOG,
                priority = CameraMediaCommandPriority.CATALOG_MUTATION_EXCLUSIVE,
            ) { context ->
                operations.queryCatalog(context, query).also { snapshot ->
                    check(snapshot.identity == query.identity) {
                        "transport changed the CatalogRuntime-owned query identity"
                    }
                }
            }
        }
    }

    val galleryGateway: GalleryMediaGateway = object : GalleryMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            validateMediaReference(media)
            return runGalleryCommand(
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.OBJECT_DETAILS,
            ) { context -> operations.readObjectInfo(context, media) }
        }

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            return runGalleryCommand(
                operation = CameraMediaCommandOperation.READ_THUMBNAIL,
                priority = CameraMediaCommandPriority.VISIBLE_THUMBNAIL,
            ) { context -> operations.readThumbnail(context, media) }
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            return runGalleryCommand(
                operation = CameraMediaCommandOperation.READ_PREVIEW,
                priority = CameraMediaCommandPriority.EXPLICIT_PREVIEW,
            ) { context -> operations.readPreview(context, media) }
        }
    }

    val downloadGateway: DownloadMediaGateway = object : DownloadMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity
        override val capabilities: CameraMediaCapabilities = this@CameraMediaScheduler.capabilities

        override suspend fun writeOriginal(
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long {
            validateMediaReference(media)
            return runDownloadExclusive(CameraMediaCommandOperation.WRITE_ORIGINAL) { context ->
                operations.writeOriginal(context, media, sink)
            }
        }

        override suspend fun writeCompressed(
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long {
            check(capabilities.supportsCompressedDownload) {
                "active camera session does not support compressed download"
            }
            validateMediaReference(media)
            return runDownloadExclusive(CameraMediaCommandOperation.WRITE_COMPRESSED) { context ->
                operations.writeCompressed(context, media, sink)
            }
        }
    }

    fun admittedGalleryGateway(lease: CameraMediaLease): GalleryMediaGateway = object : GalleryMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            validateMediaReference(media)
            return runAdmittedGalleryCommand(
                lease = lease,
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.OBJECT_DETAILS,
            ) { context -> operations.readObjectInfo(context, media) }
        }

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            return runAdmittedGalleryCommand(
                lease = lease,
                operation = CameraMediaCommandOperation.READ_THUMBNAIL,
                priority = CameraMediaCommandPriority.VISIBLE_THUMBNAIL,
            ) { context -> operations.readThumbnail(context, media) }
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            return runAdmittedGalleryCommand(
                lease = lease,
                operation = CameraMediaCommandOperation.READ_PREVIEW,
                priority = CameraMediaCommandPriority.EXPLICIT_PREVIEW,
            ) { context -> operations.readPreview(context, media) }
        }
    }

    fun admittedCatalogGateway(lease: CameraMediaLease): CatalogMediaGateway = object : CatalogMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity
        override val capabilities: CameraMediaCapabilities = this@CameraMediaScheduler.capabilities

        override suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot {
            require(query.identity.cameraID == identity.cameraID)
            require(query.identity.sessionID == identity.sessionID)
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

        override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            validateMediaReference(media)
            arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
            return runDownloadExclusive(CameraMediaCommandOperation.WRITE_ORIGINAL) { context ->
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
            return runDownloadExclusive(CameraMediaCommandOperation.WRITE_COMPRESSED) { context ->
                arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE))
                operations.writeCompressed(context, media, sink)
            }
        }
    }

    suspend fun close(reason: String): PhysicalCleanupOutcome {
        val jobs = admissionMutex.withLock {
            closed = true
            exclusiveRelease?.complete(Unit)
            exclusiveRelease = null
            activeJobs.toList()
        }
        jobs.forEach(Job::cancel)
        withContext(NonCancellable) { jobs.joinAll() }
        return operations.close(reason)
    }

    private suspend fun <T> runGalleryCommand(
        operation: CameraMediaCommandOperation,
        priority: CameraMediaCommandPriority,
        block: suspend (CameraCommandContext) -> T,
    ): T {
        val job = checkNotNull(currentCoroutineContext()[Job]) {
            "camera media command requires a coroutine Job"
        }
        while (true) {
            val gate = admissionMutex.withLock {
                check(!closed) { "camera media session is closed" }
                exclusiveRelease?.also { return@withLock it } ?: run {
                    galleryJobs += job
                    activeJobs += job
                    null
                }
            }
            if (gate == null) break
            gate.await()
        }
        try {
            return runPhysicalCommand(operation, priority, block)
        } finally {
            admissionMutex.withLock {
                galleryJobs -= job
                activeJobs -= job
            }
        }
    }

    private suspend fun <T> runAdmittedGalleryCommand(
        lease: CameraMediaLease,
        operation: CameraMediaCommandOperation,
        priority: CameraMediaCommandPriority,
        block: suspend (CameraCommandContext) -> T,
    ): T {
        val allowed = setOf(
            CameraMediaAdmissionKind.GALLERY_SHARED,
            CameraMediaAdmissionKind.HD_PREVIEW_EXCLUSIVE,
            CameraMediaAdmissionKind.CATALOG_REPLACEMENT,
        )
        arbiter.requireValid(lease, allowed)
        return runGalleryCommand(operation, priority) { context ->
            arbiter.requireValid(lease, allowed)
            block(context)
        }
    }

    private suspend fun <T> runDownloadExclusive(
        operation: CameraMediaCommandOperation,
        block: suspend (CameraCommandContext) -> T,
    ): T = downloadLeaseMutex.withLock {
        val currentJob = checkNotNull(currentCoroutineContext()[Job])
        val release = CompletableDeferred<Unit>()
        val jobsToStop = admissionMutex.withLock {
            check(!closed) { "camera media session is closed" }
            check(exclusiveRelease == null) { "download exclusive lease already active" }
            check(currentJob !in galleryJobs) {
                "download exclusive lease cannot be requested reentrantly from gallery work"
            }
            exclusiveRelease = release
            activeJobs += currentJob
            galleryJobs.toList()
        }
        try {
            jobsToStop.forEach(Job::cancel)
            withContext(NonCancellable) { jobsToStop.joinAll() }
            currentCoroutineContext().ensureActive()
            runPhysicalCommand(
                operation = operation,
                priority = CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
                block = block,
            )
        } finally {
            admissionMutex.withLock {
                if (exclusiveRelease === release) exclusiveRelease = null
                activeJobs -= currentJob
            }
            release.complete(Unit)
        }
    }

    private suspend fun <T> runPhysicalCommand(
        operation: CameraMediaCommandOperation,
        priority: CameraMediaCommandPriority,
        block: suspend (CameraCommandContext) -> T,
    ): T {
        val context = CameraCommandContext(
            commandID = UUID.randomUUID(),
            session = identity,
            operation = operation,
        )
        return lane.run(priority) {
            try {
                block(context)
            } catch (error: CancellationException) {
                val cleanup = withContext(NonCancellable) {
                    operations.drainCancelledCommand(context)
                }
                check(cleanup == PhysicalCleanupOutcome.DRAINED || cleanup == PhysicalCleanupOutcome.CLOSED)
                throw error
            }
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
