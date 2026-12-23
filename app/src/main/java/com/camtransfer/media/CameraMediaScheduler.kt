package com.camtransfer.media

import com.camtransfer.media.internal.CameraMediaCommandLane
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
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

internal interface CameraTransportTelemetrySource {
    val telemetry: CameraRuntimeTelemetrySink
    val telemetryContextProvider: () -> CameraRuntimeTelemetryContext
}

internal class CameraMediaScheduler(
    private val identity: CameraSessionIdentity,
    private val capabilities: CameraMediaCapabilities,
    private val operations: CameraTransportOperations,
    private val arbiter: CameraMediaOperationArbiter,
    private val onTransportLost: suspend (CameraMediaTransportLoss) -> Unit = {},
) {
    private val telemetrySource = operations as? CameraTransportTelemetrySource
    private val telemetry = telemetrySource?.telemetry ?: CameraRuntimeTelemetrySink.NONE
    private val lane = CameraMediaCommandLane()
    private val lifecycleMutex = Mutex()
    private val activeJobs = mutableSetOf<Job>()
    @Volatile private var closed = false
    private val transportLossReported = AtomicBoolean(false)
    @Volatile
    private var transportTerminal = false

    fun admittedGalleryGateway(lease: CameraMediaLease): GalleryMediaGateway = object : GalleryMediaGateway {
        override val identity: CameraSessionIdentity = this@CameraMediaScheduler.identity

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            validateMediaReference(media)
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.OBJECT_DETAILS,
                handle = media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED)) },
            ) { context ->
                operations.readObjectInfo(context, media)
            }
        }

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            validateMediaReference(media)
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_THUMBNAIL,
                priority = CameraMediaCommandPriority.VISIBLE_THUMBNAIL,
                handle = media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED)) },
            ) { context ->
                operations.readThumbnail(context, media)
            }
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray {
            check(capabilities.supportsHighDefinitionPreview) { "HD preview is unavailable for this session" }
            validateMediaReference(media)
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_PREVIEW,
                priority = CameraMediaCommandPriority.EXPLICIT_PREVIEW,
                handle = media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.GALLERY_SHARED)) },
            ) { context ->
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
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.QUERY_CATALOG,
                priority = CameraMediaCommandPriority.CATALOG_MUTATION_EXCLUSIVE,
                handle = null,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.CATALOG_REPLACEMENT)) },
            ) { context ->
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
            return runPhysicalCommand(
                operation = CameraMediaCommandOperation.READ_OBJECT_INFO,
                priority = CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
                handle = media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE)) },
            ) { context ->
                operations.readObjectInfo(context, media)
            }
        }

        override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            validateMediaReference(media)
            return runPhysicalCommand(
                CameraMediaCommandOperation.WRITE_ORIGINAL,
                CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
                media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE)) },
            ) { context ->
                operations.writeOriginal(context, media, sink)
            }
        }

        override suspend fun writeCompressed(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            check(capabilities.supportsCompressedDownload) {
                "active camera session does not support compressed download"
            }
            validateMediaReference(media)
            return runPhysicalCommand(
                CameraMediaCommandOperation.WRITE_COMPRESSED,
                CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE,
                media.locator.objectHandle,
                admissionCheck = { arbiter.requireValid(lease, setOf(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE)) },
            ) { context ->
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
        handle: Long?,
        admissionCheck: suspend () -> Unit,
        block: suspend (CameraCommandContext) -> T,
    ): T {
        val job = checkNotNull(currentCoroutineContext()[Job]) {
            "camera media command requires a coroutine Job"
        }
        val context = CameraCommandContext(
            commandID = UUID.randomUUID(),
            session = identity,
            operation = operation,
        )
        val startedAt = System.nanoTime()
        suspend fun reportTransportLoss(error: Throwable, causeKind: CameraMediaTransportCauseKind) {
            transportTerminal = true
            emitCommandEvent(
                event = CameraRuntimeEvent.TRANSPORT_LOST,
                command = context,
                handle = handle,
                outcome = CameraRuntimeOutcome.FAILED,
                elapsedMs = elapsedMillis(startedAt),
                transport = CameraRuntimeDiagnosticCode.of(identity.transport.name),
                errorType = CameraRuntimeDiagnosticCode.of(causeKind.name),
                retryDisposition = CameraRuntimeDiagnosticCode.of("TERMINAL"),
            )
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

        var registered = false
        var granted = false
        var terminalError: Throwable? = null
        emitCommandEvent(
            event = CameraRuntimeEvent.MEDIA_ADMISSION_REQUESTED,
            command = context,
            handle = handle,
            outcome = CameraRuntimeOutcome.ACCEPTED,
        )
        return try {
            lifecycleMutex.withLock {
                check(!closed && !transportTerminal) { "camera media session is closed" }
                activeJobs += job
                registered = true
            }
            admissionCheck()
            lane.run(priority) {
                check(!transportTerminal) { "camera media session is closed" }
                granted = true
                emitCommandEvent(
                    event = CameraRuntimeEvent.MEDIA_ADMISSION_GRANTED,
                    command = context,
                    handle = handle,
                    outcome = CameraRuntimeOutcome.ACCEPTED,
                )
                try {
                    block(context)
                } catch (error: CancellationException) {
                    val cleanup = withContext(NonCancellable) {
                        operations.drainCancelledCommand(context)
                    }
                    emitCommandEvent(
                        event = CameraRuntimeEvent.MEDIA_ADMISSION_RELEASED,
                        command = context,
                        handle = handle,
                        outcome = CameraRuntimeOutcome.CANCELLED,
                        elapsedMs = elapsedMillis(startedAt),
                        errorType = CameraRuntimeDiagnosticCode.of("CANCELLED"),
                        cleanupOutcome = CameraRuntimeDiagnosticCode.of(cleanup.name),
                    )
                    if (cleanup == PhysicalCleanupOutcome.CLOSED && !closed) {
                        reportTransportLoss(error, CameraMediaTransportCauseKind.CLOSED_CHANNEL)
                    }
                    throw error
                } catch (error: Throwable) {
                    val causeKind = CameraMediaTransportFailurePolicy.causeKind(error)
                    if (causeKind != null) {
                        reportTransportLoss(error, causeKind)
                    }
                    throw error
                }
            }
        } catch (error: Throwable) {
            terminalError = error
            if (!granted) {
                emitCommandEvent(
                    event = CameraRuntimeEvent.MEDIA_ADMISSION_REJECTED,
                    command = context,
                    handle = handle,
                    outcome = if (error is CancellationException) {
                        CameraRuntimeOutcome.CANCELLED
                    } else {
                        CameraRuntimeOutcome.REJECTED
                    },
                    elapsedMs = elapsedMillis(startedAt),
                    errorType = CameraRuntimeDiagnosticCode.of(
                        when (error) {
                            is CancellationException -> "CANCELLED"
                            is CameraMediaAdmissionDenied -> "ADMISSION_DENIED"
                            else -> "SESSION_CLOSED"
                        },
                    ),
                )
            }
            throw error
        } finally {
            if (registered) withContext(NonCancellable) {
                lifecycleMutex.withLock { activeJobs -= job }
            }
            if (granted && terminalError !is CancellationException) {
                emitCommandEvent(
                    event = CameraRuntimeEvent.MEDIA_ADMISSION_RELEASED,
                    command = context,
                    handle = handle,
                    outcome = if (terminalError == null) CameraRuntimeOutcome.SUCCESS else CameraRuntimeOutcome.FAILED,
                    elapsedMs = elapsedMillis(startedAt),
                    errorType = terminalError?.let { CameraRuntimeDiagnosticCode.of("COMMAND_FAILED") },
                )
            }
        }
    }

    private fun emitCommandEvent(
        event: CameraRuntimeEvent,
        command: CameraCommandContext,
        handle: Long?,
        outcome: CameraRuntimeOutcome,
        elapsedMs: Long? = null,
        transport: CameraRuntimeDiagnosticCode? = null,
        errorType: CameraRuntimeDiagnosticCode? = null,
        retryDisposition: CameraRuntimeDiagnosticCode? = null,
        cleanupOutcome: CameraRuntimeDiagnosticCode? = null,
    ) {
        val runtimeContext = runCatching {
            telemetrySource?.telemetryContextProvider?.invoke()
        }.getOrNull() ?: return
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = event,
                context = runtimeContext,
                owner = CameraRuntimeOwner.MEDIA_SCHEDULER,
                evidence = CameraRuntimeLogEvidence(
                    handle = handle,
                    outcome = outcome,
                    elapsedMs = elapsedMs,
                    transport = transport,
                    commandType = CameraRuntimeDiagnosticCode.of(command.operation.name),
                    errorType = errorType,
                    retryDisposition = retryDisposition,
                    cleanupOutcome = cleanupOutcome,
                ),
                correlations = CameraRuntimeCorrelationIDs(
                    commandID = CameraRuntimeCorrelationID.of(command.commandID.toString()),
                ),
            )
        )
    }

    private fun elapsedMillis(startedAt: Long): Long =
        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0)

    private fun validateMediaReference(media: CameraMediaReference) {
        require(media.identity.cameraID == identity.cameraID) {
            "media camera identity does not match active session"
        }
        require(media.locator.sessionID == identity.sessionID) {
            "media locator belongs to a stale session"
        }
    }
}
