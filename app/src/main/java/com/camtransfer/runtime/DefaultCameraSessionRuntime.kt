package com.camtransfer.runtime

import com.camtransfer.service.CameraForgetPairingResult
import com.camtransfer.catalog.CameraCatalogRuntime
import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.catalog.CatalogCandidateKind
import com.camtransfer.download.CameraDownloadRuntime
import com.camtransfer.download.CameraDownloadSubmission
import com.camtransfer.download.CameraDownloadTarget
import com.camtransfer.download.DownloadBatchOrigin
import com.camtransfer.download.DownloadAttemptKind
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.download.DownloadRuntimeState
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadSinkFactory
import com.camtransfer.download.DownloadStopDisposition
import com.camtransfer.download.DownloadSubmissionAdmission
import com.camtransfer.download.DownloadSubmissionAdmissionException
import com.camtransfer.download.DownloadTerminalOutcome
import com.camtransfer.download.DownloadTerminalOutcomeRouter
import com.camtransfer.download.DownloadTerminalRoute
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.download.LocalDownloadReconcileResult
import com.camtransfer.download.CameraDownloadRequest
import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.gallery.CameraGalleryHDPreviewFocusPolicy
import com.camtransfer.gallery.CameraGalleryHDPreviewMode
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryMode
import com.camtransfer.gallery.CameraGalleryPresentation
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaAccess
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.media.DownloadMediaGateway
import com.camtransfer.media.CameraMediaTransportLoss
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.RuntimeCommandAdmission
import com.camtransfer.persistence.RuntimeJournal
import com.camtransfer.persistence.RuntimeRecoveryJournalRecord
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.quickdownload.QuickDownloadUseCase
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import com.camtransfer.runtime.connection.CameraTransportFailureContext
import com.camtransfer.service.CameraPairingIssueException
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent as DiagnosticRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState as DiagnosticExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal typealias GalleryAccessPreparer = suspend (
    com.camtransfer.media.ActiveCameraSession,
    String,
) -> CameraMediaAccess<GalleryMediaGateway>

internal typealias CatalogReplacementAccessPreparer = suspend (
    com.camtransfer.media.ActiveCameraSession,
    String,
    suspend () -> Unit,
) -> CameraMediaAccess<CatalogMediaGateway>

internal typealias MetadataExpansionPreparer = suspend (
    GalleryMediaGateway,
    CameraGallerySnapshot,
    (CameraGallerySnapshot) -> Unit,
) -> PreparedMetadataExpansion

internal class PreparedMetadataExpansion private constructor(
    private val jobFactory: suspend () -> Job,
    private val beforeStart: () -> Unit = {},
) {
    private var started = false
    private var cancelled = false
    private var job: Job? = null

    suspend fun start(): Job {
        check(!started && !cancelled) { "metadata expansion is no longer startable" }
        started = true
        beforeStart()
        val created = jobFactory()
        if (created.isActive || created.isCompleted || created.isCancelled) {
            withContext(NonCancellable) { created.cancelAndJoin() }
            throw IllegalArgumentException("metadata expansion job factory must create a lazy unstarted job")
        }
        if (!created.start()) {
            withContext(NonCancellable) { created.cancelAndJoin() }
            error("metadata expansion job was already started")
        }
        job = created
        return created
    }

    suspend fun cancelAndJoin() {
        cancelled = true
        job?.cancelAndJoin()
    }

    companion object {
        fun fromLazyJobFactory(jobFactory: suspend () -> Job): PreparedMetadataExpansion =
            PreparedMetadataExpansion(jobFactory)

        fun testing(onStart: () -> Unit): PreparedMetadataExpansion {
            return PreparedMetadataExpansion(
                jobFactory = {
                    CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.LAZY) { }
                },
                beforeStart = onStart,
            )
        }
    }
}

private class RecoveryAdmissionException(message: String) : IllegalStateException(message)

private fun CameraRuntimeSnapshot.activeBatchID(): UUID? = when (val state = download) {
    is CameraDownloadState.Queued -> state.batchID
    is CameraDownloadState.Active -> state.batchID
    is CameraDownloadState.Stopping -> state.batchID
    is CameraDownloadState.Paused -> state.batchID
    is CameraDownloadState.Recovering -> state.batchID
    is CameraDownloadState.Failed -> state.batchID
    CameraDownloadState.Idle,
    is CameraDownloadState.Completed,
    is CameraDownloadState.Cancelled,
    -> null
}

object CameraRuntimeMediaKey {
    fun forMedia(media: CameraMediaReference, mediaVariant: String = "original"): String {
        require(mediaVariant.isNotBlank()) { "mediaVariant must not be blank" }
        return "media:${media.identity.cameraID}:${media.locator.sessionID}:" +
            "${media.locator.objectHandle}:$mediaVariant"
    }
}

class DefaultCameraSessionRuntime(
    private val journal: RuntimeJournal,
    private val mutation: SessionMutationCoordinator,
    private val sink: DownloadSink,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    private val pairNewCamera: suspend () -> String = {
        error("camera pairing is not configured")
    },
    private val confirmPairing: suspend () -> String = {
        error("camera pairing confirmation is not configured")
    },
    private val cancelPairing: () -> Unit = {},
    private val connectionPreflight: suspend (String) -> Unit = {},
    private val forgetPairingAction: suspend (String, Long) -> CameraForgetPairingResult =
        { _, _ -> error("pairing store unavailable") },
    private val catalogRuntime: CameraCatalogRuntime = CameraCatalogRuntime(telemetry = telemetry),
    private val downloadRuntime: CameraDownloadRuntime = CameraDownloadRuntime(journal, telemetry = telemetry),
    private val quickDownload: QuickDownloadUseCase = QuickDownloadUseCase(journal, telemetry = telemetry),
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val sinkFactory: DownloadSinkFactory? = null,
) : CameraSessionRuntime, ActiveSessionChildren {
    private fun sinkForNewBatch(): DownloadSink = sinkFactory?.forNew() ?: sink

    private suspend fun sinkForRecoveryBatch(batchID: UUID): DownloadSink {
        var persistedType: String? = null
        val items = journal.downloadItems(batchID)
        for (item in items) {
            persistedType = journal.downloadCommit(item.itemID)?.sinkType
            if (persistedType != null) break
        }
        return sinkFactory?.forRecovery(persistedType) ?: sink
    }
    private var galleryAccessPreparer: GalleryAccessPreparer? = null
    private var catalogReplacementAccessPreparer: CatalogReplacementAccessPreparer? = null
    private var metadataExpansionPreparer: MetadataExpansionPreparer? = null

    internal constructor(
        journal: RuntimeJournal,
        mutation: SessionMutationCoordinator,
        sink: DownloadSink,
        catalogRuntime: CameraCatalogRuntime,
        galleryAccessPreparer: GalleryAccessPreparer,
    ) : this(journal, mutation, sink, catalogRuntime = catalogRuntime) {
        this.galleryAccessPreparer = galleryAccessPreparer
    }

    internal constructor(
        journal: RuntimeJournal,
        mutation: SessionMutationCoordinator,
        sink: DownloadSink,
        catalogRuntime: CameraCatalogRuntime,
        metadataExpansionPreparer: MetadataExpansionPreparer,
    ) : this(journal, mutation, sink, catalogRuntime = catalogRuntime) {
        this.metadataExpansionPreparer = metadataExpansionPreparer
    }

    internal constructor(
        journal: RuntimeJournal,
        mutation: SessionMutationCoordinator,
        sink: DownloadSink,
        catalogRuntime: CameraCatalogRuntime,
        catalogReplacementAccessPreparer: CatalogReplacementAccessPreparer,
        metadataExpansionPreparer: MetadataExpansionPreparer,
    ) : this(journal, mutation, sink, catalogRuntime = catalogRuntime) {
        this.catalogReplacementAccessPreparer = catalogReplacementAccessPreparer
        this.metadataExpansionPreparer = metadataExpansionPreparer
    }
    private sealed interface Message {
        data class Submission(
            val envelope: CameraRuntimeCommandEnvelope,
            val result: CompletableDeferred<CameraRuntimeCommandResult>,
        ) : Message

        data class DownloadStarted(val batchID: UUID) : Message
        data class DownloadTerminal(
            val batchID: UUID,
            val state: DownloadRuntimeState,
            val rootOrigin: DownloadBatchOrigin,
            val completionPolicy: DownloadCompletionPolicy,
            val recovery: Boolean,
            val reloadGalleryAfterCompletion: Boolean,
            val previousGallery: CameraCatalogIdentity?,
        ) : Message

        data class RecoveryOfferFound(val batchID: UUID) : Message
        data class AppForegroundChanged(
            val isForeground: Boolean,
            val completed: CompletableDeferred<Unit>,
        ) : Message
        data class LocalRecoveryFinished(
            val attemptID: UUID,
            val batchID: UUID,
            val result: LocalDownloadReconcileResult?,
            val error: Throwable?,
        ) : Message
        data class TransportLost(
            val identity: CameraSessionIdentity?,
            val wifiBinding: CameraWifiTransportBinding? = null,
            val detail: String,
            val transport: CameraTransportFailureContext?,
            val originalCause: Throwable?,
            val failurePublished: CompletableDeferred<Unit>? = null,
        ) : Message

        data class GalleryIntent(
            val state: GalleryIntentState,
            val operation: GalleryIntentOperation,
            val result: CompletableDeferred<Boolean>,
        ) : Message

        data class AcknowledgeNavigation(
            val effectID: Long,
            val completed: CompletableDeferred<Unit>,
        ) : Message
    }

    private class GalleryIntentState(
        val fence: CameraSessionFence,
        val catalog: CameraCatalogIdentity,
        val gallery: CameraGallerySession,
    ) {
        val viewportRevisionMutex = Mutex()
        var latestRequestedViewportRevision = 0L
        var lastSubmittedViewportRevision = 0L
        var modeTransitionInProgress = false
    }

    private sealed interface GalleryIntentOperation {
        data class SubmitViewport(
            val handles: List<Long>,
            val revision: Long,
        ) : GalleryIntentOperation

        data class ActivateHd(
            val currentHandle: Long,
            val mode: CameraGalleryHDPreviewMode,
            val visibleHandles: List<Long> = emptyList(),
            val fullscreenHandles: List<Long>? = null,
        ) : GalleryIntentOperation

        data object ExitHd : GalleryIntentOperation
    }

    private sealed interface EventMessage {
        data class RuntimeEvent(
            val event: CameraRuntimeEvent,
            val reduced: CompletableDeferred<Unit>? = null,
        ) : EventMessage

        data class Fence(val completed: CompletableDeferred<Unit>) : EventMessage
    }

    private val mailbox = Channel<Message>(Channel.UNLIMITED)
    private val eventMailbox = Channel<EventMessage>(Channel.UNLIMITED)
    private val _snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
    override val snapshot: StateFlow<CameraRuntimeSnapshot> = _snapshot.asStateFlow()
    override val downloadProgress = downloadRuntime.progress
    private val _gallerySession = MutableStateFlow<CameraGallerySession?>(null)
    internal val gallerySession: StateFlow<CameraGallerySession?> = _gallerySession.asStateFlow()
    private val _galleryMode = MutableStateFlow(CameraGalleryMode.THUMBNAILS)
    private val _galleryIntents = MutableStateFlow<CameraGalleryIntentGateway?>(null)
    override val galleryIntents: StateFlow<CameraGalleryIntentGateway?> = _galleryIntents.asStateFlow()
    private val navigationEffects = CameraRuntimeNavigationEffectStateHolder()
    private val _navigationEffect = MutableStateFlow<CameraRuntimeNavigationEffect?>(null)
    override val navigationEffect: StateFlow<CameraRuntimeNavigationEffect?> = _navigationEffect.asStateFlow()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val galleryPresentation: StateFlow<CameraGalleryPresentation> = _gallerySession
        .flatMapLatest { gallery ->
            if (gallery == null) {
                flowOf(CameraGalleryPresentation.empty())
            } else {
                combine(
                    gallery.currentSnapshot,
                    gallery.thumbnailPipelineState,
                    gallery.hdPreviewPipelineState,
                    _galleryMode,
                ) { catalog, thumbnails, hd, mode ->
                    CameraGalleryPresentation(
                        catalog = catalog,
                        thumbnails = thumbnails,
                        hd = hd.takeIf { it.focus != null },
                        mode = mode,
                    )
                }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, CameraGalleryPresentation.empty())
    private var activeDownloadJob: Job? = null
    private var localRecoveryJob: Job? = null
    private var localRecoveryAttemptID: UUID? = null
    private var appForeground = false
    private var activeDownloadBatchID: UUID? = null
    private var galleryAccess: CameraMediaAccess<GalleryMediaGateway>? = null
    private var metadataExpansionJob: Job? = null
    private var connectionAttemptCameraID: String? = null
    private var connectionAttemptIdentity: CameraSessionIdentity? = null
    private var catalogAttemptPrevious: CameraCatalogIdentity? = null
    private var downloadGalleryRequestedCount = 0
    private var downloadGalleryAcceptedCount = 0
    private var downloadGalleryRejectedCount = 0
    @Volatile
    private var activeConnectionTask: Deferred<String>? = null
    private val wifiTransportBinding = AtomicReference<CameraWifiTransportBinding?>(null)

    init {
        mutation.installChildrenOwner(this)
        scope.launch {
            for (message in mailbox) handle(message)
        }
        scope.launch {
            for (message in eventMailbox) handleEvent(message)
        }
        scope.launch {
            journal.findRecoverableBatch()?.let { mailbox.send(Message.RecoveryOfferFound(it.batchID)) }
        }
    }

    override suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult {
        val result = CompletableDeferred<CameraRuntimeCommandResult>(scope.coroutineContext[Job])
        mailbox.send(Message.Submission(envelope, result))
        val completed = result.await()
        val fence = CompletableDeferred<Unit>(scope.coroutineContext[Job])
        eventMailbox.send(EventMessage.Fence(fence))
        fence.await()
        return completed
    }

    override fun requestConnectionCancellation() {
        activeConnectionTask?.cancel()
        cancelPairing()
    }

    override fun bindWifiTransport(binding: CameraWifiTransportBinding) {
        if (mutation.currentSession()?.identity == binding.identity) {
            wifiTransportBinding.set(binding)
        }
    }

    override fun notifyTransportLost(binding: CameraWifiTransportBinding) {
        mailbox.trySend(
            Message.TransportLost(
                identity = binding.identity,
                wifiBinding = binding,
                detail = "Camera Wi-Fi transport was lost",
                transport = CameraTransportFailureContext(
                    sessionID = binding.identity.sessionID,
                    generation = binding.identity.generation,
                    commandID = null,
                    operation = "WIFI_NETWORK",
                    causeKind = "WIFI_NETWORK_LOST",
                    causeClass = "WifiNetworkLost",
                ),
                originalCause = null,
            ),
        )
    }

    override suspend fun notifyTransportLost(loss: CameraMediaTransportLoss) {
        val published = CompletableDeferred<Unit>(scope.coroutineContext[Job])
        mailbox.send(
            Message.TransportLost(
                identity = loss.identity,
                detail = "Camera PTP transport was lost during ${loss.operation.name}: " +
                    (loss.cause.message ?: loss.cause::class.java.simpleName),
                transport = CameraTransportFailureContext(
                    sessionID = loss.identity.sessionID,
                    generation = loss.identity.generation,
                    commandID = loss.commandID,
                    operation = loss.operation.name,
                    causeKind = loss.causeKind.name,
                    causeClass = loss.cause::class.java.name,
                ),
                originalCause = loss.cause,
                failurePublished = published,
            ),
        )
        published.await()
    }

    override suspend fun setAppForeground(isForeground: Boolean) {
        val completed = CompletableDeferred<Unit>(scope.coroutineContext[Job])
        mailbox.send(Message.AppForegroundChanged(isForeground, completed))
        completed.await()
    }

    override suspend fun prepareForServiceDestruction(stopCause: String) {
        mutation.invalidateFence()
        val stopped = snapshot.value
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = DiagnosticRuntimeEvent.SYSTEM_STOPPED,
                context = telemetryContext(stopped),
                owner = CameraRuntimeOwner.RUNTIME,
                evidence = CameraRuntimeLogEvidence(outcome = CameraRuntimeOutcome.CANCELLED),
                correlations = telemetryCorrelations(stopped.execution),
            ),
        )
        val identity = when (val session = stopped.session) {
            is CameraSessionState.TransportReady -> session.identity
            is CameraSessionState.Disconnecting -> session.identity
            is CameraSessionState.Failed -> session.identity
            else -> null
        }
        val generation = identity?.generation ?:
            (stopped.session as? CameraSessionState.Connecting)?.generation ?: 0L
        val batchID = stopped.activeBatchID() ?: runCatching { journal.findRecoverableBatch()?.batchID }.getOrNull()
        runCatching {
            journal.persistRuntimeRecovery(
                RuntimeRecoveryJournalRecord(
                    lastStopCause = stopCause,
                    lastSessionID = identity?.sessionID,
                    lastGeneration = generation,
                    cameraRecoveryRequired = (stopped.execution as? CameraExecutionState.Recovering)?.kind ==
                        CameraRecoveryKind.CAMERA_TRANSFER ||
                        stopped.recovery is CameraRecoveryState.CameraTransferRequired,
                    activeBatchID = batchID,
                    updatedAtEpochMillis = clock(),
                ),
            )
        }
        runCatching { requestConnectionCancellation() }
        runCatching { localRecoveryJob?.cancelAndJoin() }
        localRecoveryJob = null
        activeDownloadBatchID?.let { activeBatchID ->
            runCatching { downloadRuntime.requestStop(activeBatchID, DownloadStopDisposition.PAUSE) }
            runCatching { activeDownloadJob?.cancelAndJoin() }
            activeDownloadJob = null
            this.activeDownloadBatchID = null
        }
        runCatching { mutation.disconnect("service-destroyed") }
    }

    override suspend fun acknowledgeNavigationEffect(effectID: Long) {
        val completed = CompletableDeferred<Unit>(scope.coroutineContext[Job])
        mailbox.send(Message.AcknowledgeNavigation(effectID, completed))
        completed.await()
    }

    override suspend fun cancelAndJoin(identity: CameraSessionIdentity) {
        cancelMetadataExpansion()
        activeDownloadBatchID?.let { batchID ->
            downloadRuntime.requestStop(batchID, DownloadStopDisposition.PAUSE)
            activeDownloadJob?.cancelAndJoin()
            publishDownloadRuntimeState(batchID)
            activeDownloadJob = null
            activeDownloadBatchID = null
        }
        _gallerySession.value?.cancelMediaPipelines()
        galleryAccess?.release()
        galleryAccess = null
        clearGalleryPublication()
        catalogRuntime.clearSession(identity)
    }

    override fun close() {
        requestConnectionCancellation()
        localRecoveryJob?.cancel()
        // A terminal download may be publishing while Android destroys the service.
        // Discard queued work and propagate cancellation to both senders and waiters.
        val stopped = CancellationException("Camera runtime closed")
        scope.cancel(stopped)
        mailbox.cancel(stopped)
        eventMailbox.cancel(stopped)
    }

    private suspend fun handle(message: Message) {
        when (message) {
            is Message.Submission -> message.result.complete(process(message.envelope))
            is Message.DownloadStarted -> {
                if (message.batchID == activeDownloadBatchID) {
                    publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Active(message.batchID)))
                }
            }
            is Message.DownloadTerminal -> finishDownload(message)
            is Message.RecoveryOfferFound -> {
                if (activeDownloadBatchID == null && _snapshot.value.recovery == CameraRecoveryState.None &&
                    journal.findRecoverableBatch()?.batchID == message.batchID
                ) {
                    publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.OfferAvailable(message.batchID)))
                }
            }
            is Message.AppForegroundChanged -> {
                handleAppForegroundChanged(message.isForeground)
                message.completed.complete(Unit)
            }
            is Message.LocalRecoveryFinished -> finishLocalRecovery(message)
            is Message.TransportLost -> handleTransportLost(message)
            is Message.GalleryIntent -> handleGalleryIntent(message)
            is Message.AcknowledgeNavigation -> {
                navigationEffects.acknowledge(message.effectID)
                _navigationEffect.value = navigationEffects.pendingEffect()
                message.completed.complete(Unit)
            }
        }
    }

    private suspend fun handleAppForegroundChanged(isForeground: Boolean) {
        appForeground = isForeground
        if (!isForeground) {
            val batchID = (snapshot.value.recovery as? CameraRecoveryState.LocalCommitRecovering)?.batchID
            localRecoveryAttemptID = null
            localRecoveryJob?.cancelAndJoin()
            localRecoveryJob = null
            if (batchID != null) {
                if (journal.findRecoverableBatch()?.batchID == batchID) {
                    publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Paused(batchID)))
                    publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.OfferAvailable(batchID)))
                } else {
                    publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Completed(batchID)))
                    publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
                }
            }
            return
        }
        if (localRecoveryJob != null || activeDownloadBatchID != null || activeDownloadJob != null) return
        val batch = journal.findRecoverableBatch() ?: return
        val attemptID = UUID.randomUUID()
        localRecoveryAttemptID = attemptID
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.LocalCommitRecovering(batch.batchID)))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Recovering(batch.batchID)))
        localRecoveryJob = scope.launch {
            val recoverySink = sinkForRecoveryBatch(batch.batchID)
            val outcome = runCatching { downloadRuntime.reconcileLocal(batch.batchID, recoverySink) }
            mailbox.send(
                Message.LocalRecoveryFinished(
                    attemptID,
                    batch.batchID,
                    outcome.getOrNull(),
                    outcome.exceptionOrNull(),
                ),
            )
        }
    }

    private suspend fun finishLocalRecovery(message: Message.LocalRecoveryFinished) {
        if (localRecoveryAttemptID != message.attemptID) return
        localRecoveryAttemptID = null
        localRecoveryJob = null
        if (!appForeground) return
        when (message.result) {
            LocalDownloadReconcileResult.Completed -> {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Completed(message.batchID)))
                publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
            }
            LocalDownloadReconcileResult.CameraTransferRequired -> {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Paused(message.batchID)))
                val missing = journal.downloadItems(message.batchID).filter { it.state != DownloadItemJournalState.COMPLETED }
                val identified = missing.isNotEmpty() && missing.all { !it.stableMediaKey.isNullOrBlank() }
                publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.CameraTransferRequired(message.batchID, identified)))
            }
            LocalDownloadReconcileResult.NoWork -> {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
                publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
            }
            null -> if (message.error !is CancellationException) {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Failed(message.batchID, recoverable = true)))
                publish(
                    CameraRuntimeEvent.RecoveryChanged(
                        CameraRecoveryState.Failed(message.batchID, "local commit recovery failed"),
                    ),
                )
            }
        }
    }

    private suspend fun handleGalleryIntent(message: Message.GalleryIntent) {
        val countsTowardDownloadSummary = activeDownloadBatchID != null
        if (countsTowardDownloadSummary) downloadGalleryRequestedCount += 1
        try {
            val accepted = when (val operation = message.operation) {
                is GalleryIntentOperation.SubmitViewport -> submitViewport(message.state, operation)
                is GalleryIntentOperation.ActivateHd -> activateHd(message.state, operation)
                GalleryIntentOperation.ExitHd -> exitHd(message.state)
            }
            val published = accepted && awaitGalleryIntentPublication(message.state, message.operation)
            if (countsTowardDownloadSummary) {
                if (published) downloadGalleryAcceptedCount += 1 else downloadGalleryRejectedCount += 1
            }
            message.result.complete(published)
        } catch (error: Throwable) {
            if (countsTowardDownloadSummary) downloadGalleryRejectedCount += 1
            message.result.completeExceptionally(error)
        }
    }

    private suspend fun submitViewport(
        state: GalleryIntentState,
        operation: GalleryIntentOperation.SubmitViewport,
    ): Boolean = state.viewportRevisionMutex.withLock {
        if (!acceptsGalleryIntent(state) || state.gallery.currentMode != CameraGalleryMode.THUMBNAILS ||
            !acceptsViewportRevision(state, operation.revision)
        ) return@withLock false
        val mediaByHandle = state.gallery.snapshot.media.associateBy { it.locator.objectHandle }
        val media = operation.handles.distinct().map { handle ->
            mediaByHandle[handle] ?: return@withLock false
        }
        if (!acceptsGalleryIntent(state) || !acceptsViewportRevision(state, operation.revision)) return@withLock false
        state.gallery.submitThumbnailViewport(media)
        state.lastSubmittedViewportRevision = operation.revision
        true
    }

    private suspend fun activateHd(
        state: GalleryIntentState,
        operation: GalleryIntentOperation.ActivateHd,
    ): Boolean {
        if (!acceptsGalleryIntent(state)) return false
        val focus = when (operation.mode) {
            CameraGalleryHDPreviewMode.FULLSCREEN -> CameraGalleryHDPreviewFocusPolicy.fullscreen(
                state.gallery.snapshot.media,
                operation.currentHandle,
                operation.fullscreenHandles,
            )
            CameraGalleryHDPreviewMode.LIST -> CameraGalleryHDPreviewFocusPolicy.list(
                state.gallery.snapshot.media,
                operation.currentHandle,
                operation.visibleHandles,
            )
        } ?: return false
        state.modeTransitionInProgress = true
        return try {
            state.gallery.closeThumbnailAdmission()
            cancelMetadataExpansion()
            state.gallery.suspendAndJoinAll()
            if (!acceptsGalleryOwner(state)) return false
            _galleryMode.value = CameraGalleryMode.HIGH_DEFINITION_PREVIEW
            state.gallery.activateOnlyHighDefinition(focus)
            true
        } finally {
            state.modeTransitionInProgress = false
        }
    }

    private suspend fun exitHd(state: GalleryIntentState): Boolean {
        if (!acceptsGalleryIntent(state)) return false
        state.modeTransitionInProgress = true
        return try {
            state.gallery.suspendAndJoinAll()
            if (!acceptsGalleryOwner(state)) return false
            _galleryMode.value = CameraGalleryMode.THUMBNAILS
            state.gallery.resumeLatestThumbnailViewport()
            resumeMetadataExpansionIfPossible()
            true
        } finally {
            state.modeTransitionInProgress = false
        }
    }

    private suspend fun awaitGalleryIntentPublication(
        state: GalleryIntentState,
        operation: GalleryIntentOperation,
    ): Boolean {
        val targetMode = when (operation) {
            is GalleryIntentOperation.ActivateHd -> CameraGalleryMode.HIGH_DEFINITION_PREVIEW
            GalleryIntentOperation.ExitHd -> CameraGalleryMode.THUMBNAILS
            is GalleryIntentOperation.SubmitViewport -> return true
        }
        return awaitGalleryModePublication(state.gallery, targetMode)
    }

    // Navigation must not expose the suspended worker from a preceding download.
    // Only wait for the combined flow after the same owner has actually resumed.
    private suspend fun awaitGalleryModePublication(
        gallery: CameraGallerySession,
        targetMode: CameraGalleryMode,
    ): Boolean {
        val catalog = gallery.snapshot.identity
        fun resumed(): Boolean {
            if (_gallerySession.value !== gallery || gallery.currentMode != targetMode ||
                !catalogRuntime.isCurrentPublished(catalog)
            ) return false
            val thumbnails = gallery.thumbnailPipelineState.value
            val hd = gallery.hdPreviewPipelineState.value
            return when (targetMode) {
                CameraGalleryMode.HIGH_DEFINITION_PREVIEW ->
                    thumbnails.isSuspended && hd.focus != null && !hd.suspended && !hd.terminal
                CameraGalleryMode.THUMBNAILS ->
                    !thumbnails.isSuspended && !thumbnails.isCancelled && thumbnails.terminalFailure == null
            }
        }
        if (!resumed()) return false
        galleryPresentation.first { presentation ->
            !resumed() || (presentation.catalog?.identity == catalog && presentation.mode == targetMode &&
                when (targetMode) {
                    CameraGalleryMode.HIGH_DEFINITION_PREVIEW ->
                        presentation.thumbnails.isSuspended && presentation.hd?.suspended == false &&
                            presentation.hd.focus == gallery.hdPreviewPipelineState.value.focus
                    CameraGalleryMode.THUMBNAILS -> !presentation.thumbnails.isSuspended
                })
        }
        return resumed()
    }

    private suspend fun handleTransportLost(message: Message.TransportLost) {
        val identity = message.identity
        if (message.wifiBinding != null && wifiTransportBinding.get() != message.wifiBinding) {
            message.failurePublished?.complete(Unit)
            return
        }
        if (identity == null || mutation.currentSession()?.identity != identity) {
            message.failurePublished?.complete(Unit)
            return
        }
        if (message.wifiBinding != null) wifiTransportBinding.compareAndSet(message.wifiBinding, null)
        try {
            mutation.terminateTransportLoss(identity, "transport-lost") {
                requestConnectionCancellation()
                publish(
                    CameraRuntimeEvent.TransportLost(
                        identity = identity,
                        issueID = UUID.randomUUID(),
                        failure = CameraConnectionFailure(
                            kind = CameraConnectionFailureKind.TRANSPORT_LOST,
                            barrier = CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
                            detail = message.detail,
                            transport = message.transport,
                        ),
                    ),
                )
                message.failurePublished?.complete(Unit)
            }
        } catch (cleanupFailure: Throwable) {
            message.originalCause?.addSuppressed(cleanupFailure)
            if (message.failurePublished?.isCompleted == false) {
                message.failurePublished.completeExceptionally(cleanupFailure)
            }
        }
    }

    private fun handleEvent(message: EventMessage) {
        when (message) {
            is EventMessage.RuntimeEvent -> {
                val previous = _snapshot.value
                val reduced = CameraRuntimeReducer.reduce(previous, message.event)
                _snapshot.value = reduced
                emitRuntimeDiagnostics(previous, reduced, message.event)
                message.reduced?.complete(Unit)
            }
            is EventMessage.Fence -> message.completed.complete(Unit)
        }
    }

    private suspend fun process(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult {
        return when (val admission = journal.acceptCommand(envelope, clock())) {
            is RuntimeCommandAdmission.Replay -> CameraRuntimeCommandResult.Replayed(
                admission.commandID,
                admission.resultReference,
            )
            is RuntimeCommandAdmission.FingerprintConflict ->
                CameraRuntimeCommandResult.FingerprintConflict(admission.existingCommandID)
            is RuntimeCommandAdmission.Accepted -> executeAccepted(envelope)
        }
    }

    private suspend fun executeAccepted(
        envelope: CameraRuntimeCommandEnvelope,
    ): CameraRuntimeCommandResult {
        return try {
            val reference = execute(envelope.command)
            journal.completeCommand(envelope.commandID, reference, clock())
            CameraRuntimeCommandResult.Completed(envelope.commandID, reference)
        } catch (error: Throwable) {
            val issueID = UUID.randomUUID()
            if (error !is RecoveryAdmissionException) when (envelope.command) {
                CameraRuntimeCommand.PairAndConnect,
                CameraRuntimeCommand.ConfirmPairingAndConnect,
                is CameraRuntimeCommand.Connect,
                -> eventMailbox.trySend(
                    EventMessage.RuntimeEvent(
                        CameraRuntimeEvent.Failed(
                            connectionAttemptIdentity(envelope.command),
                            issueID,
                            (error as? CameraPairingIssueException)?.issue,
                            newCommandAttempt = true,
                        ),
                    ),
                ).getOrThrow()
                is CameraRuntimeCommand.LoadGallery -> mutation.currentSession()?.identity?.let { session ->
                    restoreCatalogAttemptState(session)
                }
                is CameraRuntimeCommand.StartQuickDownload -> routeTerminalOutcome(
                    rootOrigin = DownloadBatchOrigin.QUICK_DOWNLOAD,
                    completionPolicy = envelope.command.completionPolicy,
                    outcome = if (error is DownloadSubmissionAdmissionException) {
                        DownloadTerminalOutcome.ADMISSION_REJECTED
                    } else {
                        DownloadTerminalOutcome.QUERY_FAILED
                    },
                    batchID = envelope.command.batchID,
                    previousGallery = catalogAttemptPrevious,
                    reason = "quick-command-failed",
                )
                is CameraRuntimeCommand.StartManualDownload -> routeTerminalOutcome(
                    rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                    outcome = if (error is DownloadSubmissionAdmissionException) {
                        DownloadTerminalOutcome.ADMISSION_REJECTED
                    } else {
                        DownloadTerminalOutcome.FAILED_TERMINAL
                    },
                    batchID = envelope.command.batchID,
                    previousGallery = previousCatalogIdentity(),
                    reason = "manual-command-failed",
                )
                is CameraRuntimeCommand.ConfirmRecovery -> {
                    val recovery = snapshot.value.recovery
                    if (recovery is CameraRecoveryState.Reconnecting ||
                        recovery is CameraRecoveryState.ResolvingMedia ||
                        recovery is CameraRecoveryState.Resuming
                    ) {
                        runCatching { mutation.disconnect("camera-recovery-failed") }
                        publish(CameraRuntimeEvent.RecoverySessionCleared)
                        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Paused(envelope.command.batchID)))
                        publish(
                            CameraRuntimeEvent.RecoveryChanged(
                                if (journal.findRecoverableBatch()?.batchID == envelope.command.batchID) {
                                    CameraRecoveryState.CameraTransferRequired(envelope.command.batchID)
                                } else CameraRecoveryState.None,
                            ),
                        )
                    }
                }
                else -> Unit
            }
            journal.completeCommand(envelope.commandID, "failed:$issueID", clock())
            CameraRuntimeCommandResult.Failed(envelope.commandID, issueID, error)
        } finally {
            if (envelope.command is CameraRuntimeCommand.LoadGallery ||
                envelope.command is CameraRuntimeCommand.StartQuickDownload
            ) catalogAttemptPrevious = null
            if (envelope.command is CameraRuntimeCommand.Connect ||
                envelope.command == CameraRuntimeCommand.PairAndConnect ||
                envelope.command == CameraRuntimeCommand.ConfirmPairingAndConnect
            ) {
                connectionAttemptCameraID = null
                connectionAttemptIdentity = null
            }
        }
    }

    private suspend fun execute(command: CameraRuntimeCommand): String? {
        requireRecoveryAdmission(command)
        return when (command) {
        CameraRuntimeCommand.PairAndConnect -> {
            val pendingIssue = _snapshot.value.startupIssue
            if (_snapshot.value.pairing == CameraPairingState.AWAITING_CONFIRMATION && pendingIssue != null) {
                throw CameraPairingIssueException(pendingIssue)
            }
            runConnectionAttempt(beforeStart = { publish(CameraRuntimeEvent.PairingScanStarted) }) {
                val cameraID = pairNewCamera()
                connect(CameraRuntimeCommand.Connect(cameraID))
            }
        }
        CameraRuntimeCommand.ConfirmPairingAndConnect -> {
            runConnectionAttempt {
                val cameraID = confirmPairing()
                publish(CameraRuntimeEvent.PairingCleared)
                cameraID
            }
        }
        is CameraRuntimeCommand.Connect -> runConnectionAttempt { connect(command) }
        is CameraRuntimeCommand.Disconnect -> disconnect(command)
        is CameraRuntimeCommand.ForgetPairing -> forgetPairing(command)
        is CameraRuntimeCommand.LoadGallery -> loadGallery(command)
        is CameraRuntimeCommand.StartManualDownload -> startManualDownload(command)
        is CameraRuntimeCommand.StartQuickDownload -> startQuickDownload(command)
        is CameraRuntimeCommand.PauseDownload -> pauseDownload(command.batchID)
        is CameraRuntimeCommand.CancelDownload -> cancelDownload(command.batchID)
        is CameraRuntimeCommand.ConfirmRecovery -> confirmRecovery(command.batchID)
        is CameraRuntimeCommand.DiscardRecovery -> discardRecovery(command)
        }
    }

    private fun requireRecoveryAdmission(command: CameraRuntimeCommand) {
        if (!command.requiresPhysicalCameraSession()) return
        val recovery = snapshot.value.recovery
        val allowed = recovery == CameraRecoveryState.None ||
            recovery is CameraRecoveryState.CameraTransferRequired &&
            command is CameraRuntimeCommand.ConfirmRecovery
        if (!allowed) {
            throw RecoveryAdmissionException("physical camera command is blocked until local recovery is resolved")
        }
    }

    private fun CameraRuntimeCommand.requiresPhysicalCameraSession(): Boolean =
        this == CameraRuntimeCommand.PairAndConnect ||
            this == CameraRuntimeCommand.ConfirmPairingAndConnect ||
            this is CameraRuntimeCommand.Connect ||
            this is CameraRuntimeCommand.LoadGallery ||
            this is CameraRuntimeCommand.StartManualDownload ||
            this is CameraRuntimeCommand.StartQuickDownload ||
            this is CameraRuntimeCommand.ConfirmRecovery

    private suspend fun runConnectionAttempt(
        beforeStart: suspend () -> Unit = {},
        attempt: suspend () -> String,
    ): String {
        val task = scope.async(start = CoroutineStart.LAZY) { attempt() }
        activeConnectionTask = task
        return try {
            beforeStart()
            task.await()
        } finally {
            if (activeConnectionTask === task) activeConnectionTask = null
        }
    }

    private suspend fun connect(command: CameraRuntimeCommand.Connect): String {
        connectionPreflight(command.cameraID)
        prepareForNewConnection("replace-session")
        connectionAttemptCameraID = command.cameraID
        val session = connectMutation(command.cameraID)
        catalogRuntime.beginSession(session.identity)
        publish(CameraRuntimeEvent.SessionReady(session.identity))
        return session.identity.sessionID.toString()
    }

    private suspend fun loadGallery(
        command: CameraRuntimeCommand.LoadGallery,
        previous: CameraCatalogIdentity? = previousCatalogIdentity(),
    ): String {
        val session = requireNotNull(mutation.currentSession()) { "camera session is not connected" }
        val catalogAccess = acquireCatalogReplacementAccess(
            session,
            "catalog:${command.queryFingerprint}",
        ) {
            cancelMetadataExpansion()
            _gallerySession.value?.suspendMediaPipelines()
            galleryAccess?.release()
            galleryAccess = null
        }
        val previousGallery = _gallerySession.value
        val previousIntents = _galleryIntents.value
        val previousMode = _galleryMode.value
        catalogAttemptPrevious = previous
        val nextCatalogGeneration =
            (catalogRuntime.publishedGallery.value?.identity?.catalogGeneration ?: 0) + 1
        publish(CameraRuntimeEvent.CatalogLoading(session.identity, nextCatalogGeneration))
        val resolution = try {
            catalogRuntime.query(catalogAccess.gateway, command.queryFingerprint)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                catalogAccess.release()
                restoreGalleryAdmission(session)
            }
            throw error
        } finally {
            catalogAccess.release()
        }
        val installation = catalogRuntime.prepareGalleryInstallation(resolution)
        val prepared = installation.snapshot
        val newGalleryAccess = try {
            prepareGalleryAccess(session, "gallery:${prepared.identity.snapshotID}")
        } catch (error: Throwable) {
            withContext(NonCancellable) { restoreGalleryAdmission(session) }
            throw error
        }
        val gallery = CameraGallerySession(
            snapshot = prepared,
            gateway = newGalleryAccess.gateway,
            isCurrentCatalog = catalogRuntime::isCurrentPublished,
            requestDisconnect = { reason ->
                if (mutation.isCurrent(session.identity)) {
                    scope.launch {
                        send(
                            CameraRuntimeCommandEnvelope(
                                commandID = UUID.randomUUID(),
                                idempotencyKey = "gallery-exit:${prepared.identity.snapshotID}",
                                payloadFingerprint = reason.ifBlank { "gallery-exit" },
                                command = CameraRuntimeCommand.Disconnect(reason),
                            ),
                        )
                    }
                }
            },
            scope = scope,
            telemetry = telemetry,
            telemetryContext = CameraRuntimeTelemetryContext(
                sessionID = CameraRuntimeCorrelationID.of(session.identity.sessionID.toString()),
                generation = session.identity.generation,
                executionState = DiagnosticExecutionState.GALLERY_READY,
            ),
        )
        val preparedMetadata = try {
            prepareMetadataExpansion(newGalleryAccess.gateway, prepared, gallery::publishSnapshot)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                newGalleryAccess.release()
                restoreGalleryAdmission(session)
            }
            throw error
        }
        val published = try {
            catalogRuntime.commitGalleryInstallation(installation)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                preparedMetadata.cancelAndJoin()
                newGalleryAccess.release()
                restoreGalleryAdmission(session)
            }
            throw error
        }
        try {
            galleryAccess = newGalleryAccess
            _galleryMode.value = CameraGalleryMode.THUMBNAILS
            _gallerySession.value = gallery
            _galleryIntents.value = galleryIntentGateway(session.identity, published.identity, gallery)
            publish(CameraRuntimeEvent.CatalogValidated(session.identity, published.identity))
            publish(CameraRuntimeEvent.GalleryPublished(published.identity, session.identity.generation))
            metadataExpansionJob = preparedMetadata.start()
            publishNavigation(CameraRuntimeNavigationDestination.Gallery)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                preparedMetadata.cancelAndJoin()
                check(catalogRuntime.rollbackGalleryInstallation(installation))
                galleryAccess = null
                _gallerySession.value = previousGallery
                _galleryIntents.value = previousIntents
                _galleryMode.value = previousMode
                newGalleryAccess.release()
                restoreGalleryAdmission(session)
            }
            throw error
        }
        previousGallery?.let { old -> scope.launch { old.cancelMediaPipelines() } }
        return published.identity.snapshotID.toString()
    }

    private suspend fun startManualDownload(
        command: CameraRuntimeCommand.StartManualDownload,
    ): String {
        check(activeDownloadJob == null) { "another download batch is active" }
        val session = requireNotNull(mutation.currentSession()) { "camera session is not connected" }
        when (val admission = downloadRuntime.preflight(
            DownloadAttemptKind.NORMAL,
            null,
            telemetryContext(snapshot.value),
            command.batchID,
            command.mediaKeys.size,
        )) {
            DownloadSubmissionAdmission.Accepted -> Unit
            is DownloadSubmissionAdmission.RecoverableBatchExists -> throw DownloadSubmissionAdmissionException(admission)
        }
        cancelMetadataExpansion()
        val gallery = requireNotNull(catalogRuntime.publishedGallery.value) { "Gallery is not published" }
        val mediaByKey = gallery.media.associateBy(CameraRuntimeMediaKey::forMedia)
        val selected = command.mediaKeys.map { key ->
            requireNotNull(mediaByKey[key]) { "download media key is not in the current Gallery: $key" }
        }
        publish(CameraRuntimeEvent.DownloadAdmissionStarted(command.batchID))
        val access = try {
            acquireDownloadAccess(session, command.batchID)
        } catch (error: Throwable) {
            publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
            throw error
        }
        var handedOff = false
        try {
            val hydrated =
                catalogRuntime.hydrateSelectedMedia(
                    gatewayIdentity = access.gateway.identity,
                    readObjectInfo = access.gateway::readObjectInfo,
                    snapshot = gallery,
                    orderedHandles = selected.map { it.locator.objectHandle },
                )
            val submission = CameraDownloadSubmission(
                submissionID = command.batchID,
                rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
                attemptKind = DownloadAttemptKind.NORMAL,
                requests = hydrated.map { CameraDownloadRequest(it.locator, it.identity, command.mode) },
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(session.identity)),
                priorGalleryIdentity = gallery.identity,
                entitlementLeaseID = "manual:${command.batchID}",
            )
            handedOff = true
            return launchDownload(
                batchID = command.batchID,
                rootOrigin = submission.rootOrigin,
                completionPolicy = submission.completionPolicy,
                recovery = false,
                reloadGalleryAfterCompletion = false,
                previousGallery = gallery.identity,
                onFinished = { releaseDownloadAccess(session, access) },
            ) { onAccepted ->
                downloadRuntime.submit(access.gateway, submission, hydrated, sinkForNewBatch(), onAccepted)
            }.toString()
        } finally {
            if (!handedOff) withContext(NonCancellable) {
                releaseDownloadAccess(session, access)
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
            }
        }
    }

    private suspend fun startQuickDownload(
        command: CameraRuntimeCommand.StartQuickDownload,
    ): String {
        check(activeDownloadJob == null) { "another download batch is active" }
        when (val admission = downloadRuntime.preflight(
            DownloadAttemptKind.NORMAL,
            null,
            telemetryContext(snapshot.value),
            command.batchID,
            requestedCount = null,
        )) {
            DownloadSubmissionAdmission.Accepted -> Unit
            is DownloadSubmissionAdmission.RecoverableBatchExists -> throw DownloadSubmissionAdmissionException(admission)
        }
        cancelMetadataExpansion()
        val current = mutation.currentSession()
        if (current == null || current.identity.cameraID != command.cameraID) {
            current?.let {
                disconnect(CameraRuntimeCommand.Disconnect("quick-download-switch-camera"))
            }
            connect(CameraRuntimeCommand.Connect(command.cameraID))
        }
        val session = requireNotNull(mutation.currentSession())
        val previousGallery = if (
            command.completionPolicy == DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY
        ) {
            previousCatalogIdentity().also {
                catalogAttemptPrevious = it
            }
        } else {
            null
        }
        publish(CameraRuntimeEvent.QuickQueryStarted(session.identity, command.batchID))
        val catalogAccess = session.acquireCatalogReplacementAccess("quick-catalog:${command.batchID}") {
            cancelMetadataExpansion()
            _gallerySession.value?.suspendMediaPipelines()
            galleryAccess?.release()
            galleryAccess = null
        }
        val selection = try {
            quickDownload.select(
                catalogRuntime = catalogRuntime,
                gateway = catalogAccess.gateway,
                rule = command.rule,
                queryFingerprint = "quick:${command.batchID}:${command.rule.hashCode()}",
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                catalogAccess.release()
                restoreGalleryAdmission(session)
            }
            throw error
        } finally {
            catalogAccess.release()
        }
        if (selection.media.isEmpty()) {
            restoreGalleryAdmission(session)
            routeTerminalOutcome(
                rootOrigin = DownloadBatchOrigin.QUICK_DOWNLOAD,
                completionPolicy = command.completionPolicy,
                outcome = DownloadTerminalOutcome.NO_MATCH,
                batchID = command.batchID,
                previousGallery = previousGallery,
                reason = "no-match",
            )
            return "no-match:${command.batchID}"
        }
        publish(CameraRuntimeEvent.DownloadAdmissionStarted(command.batchID))
        val access = acquireDownloadAccess(session, command.batchID)
        var handedOff = false
        try {
            val hydrated =
                catalogRuntime.hydrateSelectedMedia(
                    gatewayIdentity = access.gateway.identity,
                    readObjectInfo = access.gateway::readObjectInfo,
                    resolution = selection.resolution,
                    orderedHandles = selection.media.map { it.locator.objectHandle },
                )
            val submission = CameraDownloadSubmission(
                submissionID = command.batchID,
                rootOrigin = DownloadBatchOrigin.QUICK_DOWNLOAD,
                attemptKind = DownloadAttemptKind.NORMAL,
                requests = hydrated.map { CameraDownloadRequest(it.locator, it.identity, command.mode) },
                completionPolicy = command.completionPolicy,
                target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(session.identity)),
                priorGalleryIdentity = previousGallery,
                entitlementLeaseID = "quick:${command.batchID}",
            )
            handedOff = true
            return launchDownload(
                batchID = command.batchID,
                rootOrigin = submission.rootOrigin,
                completionPolicy = submission.completionPolicy,
                recovery = false,
                reloadGalleryAfterCompletion = false,
                previousGallery = previousGallery,
                onFinished = {
                    if (command.completionPolicy == DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY) {
                        releaseDownloadAccess(session, access)
                    } else {
                        access.release()
                    }
                },
            ) { onAccepted ->
                downloadRuntime.submit(access.gateway, submission, hydrated, sinkForNewBatch(), onAccepted)
            }.toString()
        } finally {
            if (!handedOff) withContext(NonCancellable) {
                releaseDownloadAccess(session, access)
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
            }
        }
    }

    private suspend fun pauseDownload(batchID: UUID): String {
        require(activeDownloadBatchID == batchID) { "download batch is not active" }
        check(downloadRuntime.requestStop(batchID, DownloadStopDisposition.PAUSE))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Stopping(batchID)))
        activeDownloadJob?.cancelAndJoin()
        publishDownloadRuntimeState(batchID)
        activeDownloadJob = null
        activeDownloadBatchID = null
        resumeMetadataExpansionIfPossible()
        return batchID.toString()
    }

    private suspend fun cancelDownload(batchID: UUID): String {
        require(activeDownloadBatchID == batchID) { "download batch is not active" }
        check(downloadRuntime.requestStop(batchID, DownloadStopDisposition.CANCEL))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Stopping(batchID)))
        activeDownloadJob?.cancelAndJoin()
        publishDownloadRuntimeState(batchID)
        activeDownloadJob = null
        activeDownloadBatchID = null
        resumeMetadataExpansionIfPossible()
        return batchID.toString()
    }

    private suspend fun confirmRecovery(batchID: UUID): String {
        check(activeDownloadJob == null) { "another download batch is active" }
        val required = snapshot.value.recovery as? CameraRecoveryState.CameraTransferRequired
        require(required?.batchID == batchID && required.canIdentifyMedia) {
            "camera transfer recovery must be required by completed local reconciliation"
        }
        val batch = requireNotNull(journal.findRecoverableBatch()) { "recovery offer no longer exists" }
        require(batch.batchID == batchID) { "recovery batch does not match the current offer" }
        val recoveryItems = journal.downloadItems(batchID).filter { it.state != DownloadItemJournalState.COMPLETED }
        require(recoveryItems.isNotEmpty() && recoveryItems.all { !it.stableMediaKey.isNullOrBlank() })
        connectionPreflight(batch.cameraID)
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Reconnecting(batchID)))
        prepareForNewConnection("recovery-new-session")
        connectionAttemptCameraID = batch.cameraID
        val session = connectMutation(batch.cameraID)
        catalogRuntime.beginSession(session.identity)
        publish(CameraRuntimeEvent.SessionReady(session.identity))
        connectionAttemptCameraID = null
        connectionAttemptIdentity = null
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.ResolvingMedia(batchID)))
        val catalogAccess = session.acquireCatalogReplacementAccess("recovery-catalog:$batchID") { }
        val resolution = try {
            catalogRuntime.query(
                catalogAccess.gateway,
                "recovery:$batchID",
                CatalogCandidateKind.EPHEMERAL,
            )
        } finally {
            catalogAccess.release()
        }
        val mediaByStableKey = resolution.media.groupBy { DownloadRecoveryPolicy.stableMediaKey(it.identity) }
        val completionPolicy = DownloadCompletionPolicy.valueOf(batch.completionPolicy)
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Resuming(batchID)))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Recovering(batchID)))
        val matchedPairs = recoveryItems.mapNotNull { item ->
            val stableKey = item.stableMediaKey ?: return@mapNotNull null
            val media = mediaByStableKey[stableKey]?.singleOrNull() ?: resolution.media.filter {
                DownloadRecoveryPolicy.matchesPathCandidate(stableKey, it.identity)
            }.singleOrNull() ?: return@mapNotNull null
            item to media
        }
        require(matchedPairs.size == recoveryItems.size) { "cannot identify every pending object" }
        val matched = matchedPairs.map { it.second }
        val access = acquireDownloadAccess(session, batchID)
        var handedOff = false
        try {
            val hydrated =
                catalogRuntime.hydrateSelectedMedia(
                    gatewayIdentity = access.gateway.identity,
                    readObjectInfo = access.gateway::readObjectInfo,
                    resolution = resolution,
                    orderedHandles = matched.map { it.locator.objectHandle },
                )
            val submission = CameraDownloadSubmission(
                submissionID = batchID,
                rootOrigin = DownloadBatchOrigin.valueOf(batch.rootOrigin),
                attemptKind = DownloadAttemptKind.RECOVERY,
                requests = matchedPairs.zip(hydrated).map { (pair, media) ->
                    val item = pair.first
                    CameraDownloadRequest(
                        locator = media.locator,
                        identity = media.identity,
                        mode = DownloadTransferMode.valueOf(item.transferMode),
                    )
                },
                completionPolicy = completionPolicy,
                target = CameraDownloadTarget.CameraSessionTarget(
                    fence = CameraSessionFence.from(session.identity),
                    persistedBatchID = batchID,
                ),
                entitlementLeaseID = batch.entitlementLeaseID,
            )
            handedOff = true
            launchDownload(
                batchID,
                submission.rootOrigin,
                completionPolicy,
                recovery = true,
                reloadGalleryAfterCompletion = false,
                previousGallery = null,
                onFinished = { access.release() },
            ) { onAccepted ->
                downloadRuntime.submit(access.gateway, submission, hydrated, sinkForRecoveryBatch(batchID), onAccepted)
            }
        } finally {
            if (!handedOff) withContext(NonCancellable) {
                releaseDownloadAccess(session, access)
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
            }
        }
        return batchID.toString()
    }

    private suspend fun launchDownload(
        batchID: UUID,
        rootOrigin: DownloadBatchOrigin,
        completionPolicy: DownloadCompletionPolicy,
        recovery: Boolean,
        reloadGalleryAfterCompletion: Boolean,
        previousGallery: CameraCatalogIdentity?,
        onFinished: suspend () -> Unit = {},
        block: suspend (suspend (UUID) -> Unit) -> UUID,
    ): UUID {
        downloadGalleryRequestedCount = 0
        downloadGalleryAcceptedCount = 0
        downloadGalleryRejectedCount = 0
        val accepted = CompletableDeferred<UUID>()
        activeDownloadBatchID = batchID
        activeDownloadJob = scope.launch {
            try {
                val completedBatchID = try {
                    block { acceptedBatchID ->
                        accepted.complete(acceptedBatchID)
                        mailbox.send(Message.DownloadStarted(acceptedBatchID))
                    }
                } finally {
                    withContext(NonCancellable) { onFinished() }
                }
                mailbox.send(
                    Message.DownloadTerminal(
                        completedBatchID,
                        downloadRuntime.state.value,
                        rootOrigin,
                        completionPolicy,
                        recovery,
                        reloadGalleryAfterCompletion,
                        previousGallery,
                    ),
                )
            } catch (cancelled: CancellationException) {
                if (!accepted.isCompleted) accepted.completeExceptionally(cancelled)
                withContext(NonCancellable) {
                    mailbox.send(
                        Message.DownloadTerminal(
                            batchID,
                            downloadRuntime.state.value,
                            rootOrigin,
                            completionPolicy,
                            recovery,
                            reloadGalleryAfterCompletion,
                            previousGallery,
                        ),
                    )
                }
            } catch (error: Throwable) {
                if (!accepted.isCompleted) accepted.completeExceptionally(error)
                mailbox.send(
                    Message.DownloadTerminal(
                        batchID,
                        downloadRuntime.state.value,
                        rootOrigin,
                        completionPolicy,
                        recovery,
                        reloadGalleryAfterCompletion,
                        previousGallery,
                    ),
                )
            }
        }
        val acceptedBatchID = accepted.await()
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Queued(acceptedBatchID)))
        return acceptedBatchID
    }

    private suspend fun acquireDownloadAccess(
        session: com.camtransfer.media.ActiveCameraSession,
        batchID: UUID,
    ): CameraMediaAccess<DownloadMediaGateway> = session.acquireDownloadExclusiveAccess(
        ownerID = "download:$batchID",
    ) {
        cancelMetadataExpansion()
        _gallerySession.value?.suspendMediaPipelines()
        galleryAccess?.release()
        galleryAccess = null
    }

    private suspend fun releaseDownloadAccess(
        session: com.camtransfer.media.ActiveCameraSession,
        access: CameraMediaAccess<DownloadMediaGateway>,
    ) {
        access.release()
        val gallery = _gallerySession.value ?: return
        if (mutation.currentSession() !== session) return
        val replacement = session.acquireGalleryAccess("gallery-resume:${gallery.snapshot.identity.snapshotID}")
        galleryAccess = replacement
        gallery.replaceGateway(replacement.gateway)
        gallery.resumeMediaPipelines()
        startMetadataExpansion(replacement.gateway)
    }

    private suspend fun finishDownload(message: Message.DownloadTerminal) {
        if (activeDownloadBatchID != message.batchID) {
            if (activeDownloadBatchID != null || localRecoveryJob != null) return
            if (journal.downloadBatch(message.batchID) == null) return
        }
        publishDownloadRuntimeState(message.batchID, message.state)
        emitDownloadGalleryRequestSummary(message.batchID)
        activeDownloadJob = null
        activeDownloadBatchID = null
        val outcome = when (val state = message.state) {
            is DownloadRuntimeState.Completed -> DownloadTerminalOutcome.COMPLETED
            is DownloadRuntimeState.Cancelled -> DownloadTerminalOutcome.USER_CANCELLED
            is DownloadRuntimeState.Paused -> DownloadTerminalOutcome.PAUSED
            is DownloadRuntimeState.Failed -> if (state.recoverable) {
                DownloadTerminalOutcome.FAILED_RECOVERABLE
            } else {
                DownloadTerminalOutcome.FAILED_TERMINAL
            }
            DownloadRuntimeState.Idle,
            is DownloadRuntimeState.Queued,
            is DownloadRuntimeState.Active,
            is DownloadRuntimeState.Stopping,
            -> DownloadTerminalOutcome.SYSTEM_STOPPED
        }
        if (message.recovery) {
            val state = when (outcome) {
                DownloadTerminalOutcome.PAUSED, DownloadTerminalOutcome.FAILED_RECOVERABLE,
                DownloadTerminalOutcome.SYSTEM_STOPPED -> CameraRecoveryState.Failed(message.batchID, "recovery interrupted")
                else -> CameraRecoveryState.None
            }
            publish(CameraRuntimeEvent.RecoveryChanged(state))
        }
        routeTerminalOutcome(
            rootOrigin = message.rootOrigin,
            completionPolicy = message.completionPolicy,
            outcome = outcome,
            batchID = message.batchID,
            previousGallery = message.previousGallery,
            reason = "download-${outcome.name.lowercase()}",
            reloadGallery = message.reloadGalleryAfterCompletion,
        )
    }

    private suspend fun routeTerminalOutcome(
        rootOrigin: DownloadBatchOrigin,
        completionPolicy: DownloadCompletionPolicy,
        outcome: DownloadTerminalOutcome,
        batchID: UUID,
        previousGallery: CameraCatalogIdentity?,
        reason: String,
        reloadGallery: Boolean = false,
    ) {
        when (
            DownloadTerminalOutcomeRouter.route(
                rootOrigin = rootOrigin,
                completionPolicy = completionPolicy,
                outcome = outcome,
                transportHealthy = mutation.currentSession() != null,
            )
        ) {
            DownloadTerminalRoute.ReturnToGallery -> {
                val session = mutation.currentSession()?.identity
                val gallery = _gallerySession.value
                val canReuse = session != null && previousGallery != null &&
                    gallery != null && gallery.snapshot.identity == previousGallery &&
                    catalogRuntime.isCurrentPublished(previousGallery) && galleryAccess != null && !reloadGallery
                if (canReuse) {
                    if (!awaitGalleryModePublication(gallery, gallery.currentMode)) return
                    publish(CameraRuntimeEvent.GalleryPublished(previousGallery, session.generation))
                    galleryAccess?.gateway?.let { startMetadataExpansion(it) }
                    publishNavigation(CameraRuntimeNavigationDestination.Gallery)
                } else if (session != null) {
                    reloadGalleryRecoverably(batchID, previousGallery, reason)
                } else {
                    publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
                }
            }
            DownloadTerminalRoute.DisconnectToHome -> {
                if (mutation.currentSession() != null) {
                    disconnect(CameraRuntimeCommand.Disconnect(reason))
                } else {
                    publishNavigation(CameraRuntimeNavigationDestination.Home)
                }
            }
            DownloadTerminalRoute.PreserveRecovery -> resumeMetadataExpansionIfPossible()
        }
    }

    private suspend fun restoreCatalogAttemptState(session: CameraSessionIdentity) {
        restoreGalleryAdmission(requireNotNull(mutation.currentSession()))
        val previous = catalogAttemptPrevious
        if (previous != null && catalogRuntime.isCurrentPublished(previous)) {
            publish(CameraRuntimeEvent.GalleryPublished(previous, session.generation))
        } else {
            publish(CameraRuntimeEvent.CatalogFailedRecoverable(session, previous))
        }
    }

    private suspend fun prepareGalleryAccess(
        session: com.camtransfer.media.ActiveCameraSession,
        ownerID: String,
    ): CameraMediaAccess<GalleryMediaGateway> =
        galleryAccessPreparer?.invoke(session, ownerID) ?: session.acquireGalleryAccess(ownerID)

    private suspend fun acquireCatalogReplacementAccess(
        session: com.camtransfer.media.ActiveCameraSession,
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaAccess<CatalogMediaGateway> =
        catalogReplacementAccessPreparer?.invoke(session, ownerID, suspendAndJoin)
            ?: session.acquireCatalogReplacementAccess(ownerID, suspendAndJoin)

    private suspend fun prepareMetadataExpansion(
        gateway: GalleryMediaGateway,
        snapshot: CameraGallerySnapshot,
        onSnapshot: (CameraGallerySnapshot) -> Unit,
    ): PreparedMetadataExpansion = metadataExpansionPreparer?.invoke(gateway, snapshot, onSnapshot)
        ?: PreparedMetadataExpansion.fromLazyJobFactory {
            catalogRuntime.startMetadataExpansion(
                gateway = gateway,
                snapshot = snapshot,
                onSnapshot = onSnapshot,
                scope = scope,
                start = CoroutineStart.LAZY,
            )
        }

    private suspend fun restoreGalleryAdmission(
        session: com.camtransfer.media.ActiveCameraSession,
    ) {
        val gallery = _gallerySession.value ?: return
        if (!catalogRuntime.isCurrentPublished(gallery.snapshot.identity)) return
        if (galleryAccess != null) return
        val replacement = session.acquireGalleryAccess("gallery-query-restore:${gallery.snapshot.identity.snapshotID}")
        galleryAccess = replacement
        gallery.replaceGateway(replacement.gateway)
        gallery.resumeMediaPipelines()
        startMetadataExpansion(replacement.gateway)
    }

    private suspend fun reloadGalleryRecoverably(
        batchID: UUID,
        previousGallery: CameraCatalogIdentity?,
        reason: String = "download",
    ) {
        try {
            loadGallery(
                CameraRuntimeCommand.LoadGallery("post-quick-$reason:$batchID"),
                previousGallery,
            )
        } catch (_: Throwable) {
            mutation.currentSession()?.identity?.let { session ->
                publish(CameraRuntimeEvent.CatalogFailedRecoverable(session, previousGallery))
            }
        } finally {
            catalogAttemptPrevious = null
        }
    }

    private suspend fun publishDownloadRuntimeState(
        batchID: UUID,
        state: DownloadRuntimeState = downloadRuntime.state.value,
    ) {
        val snapshotState = when (state) {
            DownloadRuntimeState.Idle -> CameraDownloadState.Idle
            is DownloadRuntimeState.Queued -> CameraDownloadState.Queued(batchID)
            is DownloadRuntimeState.Active -> CameraDownloadState.Active(batchID)
            is DownloadRuntimeState.Stopping -> CameraDownloadState.Stopping(batchID)
            is DownloadRuntimeState.Paused -> CameraDownloadState.Paused(batchID)
            is DownloadRuntimeState.Completed -> CameraDownloadState.Completed(batchID)
            is DownloadRuntimeState.Cancelled -> CameraDownloadState.Cancelled(batchID)
            is DownloadRuntimeState.Failed -> CameraDownloadState.Failed(batchID, state.recoverable)
        }
        publish(CameraRuntimeEvent.DownloadChanged(snapshotState))
    }

    private suspend fun disconnect(command: CameraRuntimeCommand.Disconnect): String {
        requestConnectionCancellation()
        wifiTransportBinding.set(null)
        cancelMetadataExpansion()
        val current = mutation.currentSession()?.identity
        if (current == null) {
            publish(CameraRuntimeEvent.PairingCleared)
            offerInterruptedBatch()
            publishNavigation(CameraRuntimeNavigationDestination.Home)
            return "pairing-cancelled"
        }
        publish(CameraRuntimeEvent.Disconnecting(current))
        mutation.disconnect(command.reason)
        publish(CameraRuntimeEvent.Disconnected(current))
        offerInterruptedBatch()
        publishNavigation(CameraRuntimeNavigationDestination.Home)
        return "disconnected"
    }

    private suspend fun offerInterruptedBatch() {
        if (snapshot.value.recovery != CameraRecoveryState.None) return
        journal.findRecoverableBatch()?.let {
            publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.OfferAvailable(it.batchID)))
        }
    }

    private fun publishNavigation(destination: CameraRuntimeNavigationDestination) {
        _navigationEffect.value = navigationEffects.publish(destination)
    }

    private suspend fun forgetPairing(command: CameraRuntimeCommand.ForgetPairing): String {
        // An active session or pending pairing owns its transport until explicit disconnect.
        if (mutation.currentSession() != null || snapshot.value.pairing != CameraPairingState.IDLE) {
            return CameraForgetPairingResult.SESSION_BUSY.name
        }
        val result = forgetPairingAction(command.cameraID, command.selectionRevision)
        if (result == CameraForgetPairingResult.FORGOTTEN || result == CameraForgetPairingResult.SYSTEM_SETTINGS_REQUIRED) {
            publish(CameraRuntimeEvent.PairingCleared)
        }
        return result.name
    }

    private suspend fun prepareForNewConnection(reason: String) {
        wifiTransportBinding.set(null)
        val current = mutation.currentSession()?.identity ?: return
        cancelMetadataExpansion()
        publish(CameraRuntimeEvent.Disconnecting(current))
        mutation.disconnect(reason)
        publish(CameraRuntimeEvent.Disconnected(current))
    }

    private suspend fun startMetadataExpansion(gateway: com.camtransfer.media.GalleryMediaGateway) {
        cancelMetadataExpansion()
        val gallery = _gallerySession.value ?: return
        if (gallery.currentMode != CameraGalleryMode.THUMBNAILS) return
        val snapshot = gallery.currentSnapshot.value
        if (snapshot.media.none { !it.metadataResolved }) return
        metadataExpansionJob = catalogRuntime.startMetadataExpansion(
            gateway = gateway,
            snapshot = snapshot,
            scope = scope,
            onSnapshot = gallery::publishSnapshot,
        )
    }

    private suspend fun cancelMetadataExpansion() {
        metadataExpansionJob?.cancelAndJoin()
        metadataExpansionJob = null
    }

    private suspend fun resumeMetadataExpansionIfPossible() {
        galleryAccess?.gateway?.let { startMetadataExpansion(it) }
    }

    private suspend fun discardRecovery(command: CameraRuntimeCommand.DiscardRecovery): String {
        check(activeDownloadJob == null && activeDownloadBatchID == null) { "download still active" }
        val batchID = command.batchID
        require(snapshot.value.pendingRecoveryBatch() == batchID &&
            journal.findRecoverableBatch()?.batchID == batchID
        ) { "stale recovery confirmation" }
        localRecoveryAttemptID = null
        localRecoveryJob?.cancelAndJoin()
        localRecoveryJob = null
        try {
            check(downloadRuntime.discard(batchID, sinkForRecoveryBatch(batchID))) { "recovery batch changed" }
        } catch (error: Throwable) {
            if (journal.findRecoverableBatch()?.batchID == batchID) {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Failed(batchID, recoverable = true)))
                publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Failed(batchID, "discard failed")))
            } else {
                publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
                publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
            }
            throw error
        }
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Idle))
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Discarded(batchID)))
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
        return command.batchID.toString()
    }

    private fun galleryIntentGateway(
        session: CameraSessionIdentity,
        catalog: CameraCatalogIdentity,
        gallery: CameraGallerySession,
    ): CameraGalleryIntentGateway {
        val state = GalleryIntentState(CameraSessionFence.from(session), catalog, gallery)
        return object : CameraGalleryIntentGateway {
            override suspend fun submitViewport(handles: List<Long>, revision: Long): Boolean {
                state.viewportRevisionMutex.withLock {
                    state.latestRequestedViewportRevision = maxOf(
                        state.latestRequestedViewportRevision,
                        revision,
                    )
                }
                return dispatchGalleryIntent(
                    state,
                    GalleryIntentOperation.SubmitViewport(handles, revision),
                )
            }

            override suspend fun activateHd(
                currentHandle: Long,
                mode: CameraGalleryHDPreviewMode,
                fullscreenHandles: List<Long>?,
            ): Boolean {
                return dispatchGalleryIntent(state, GalleryIntentOperation.ActivateHd(
                    currentHandle, mode, fullscreenHandles = fullscreenHandles?.toList(),
                ))
            }

            override suspend fun submitHdViewport(handles: List<Long>): Boolean {
                val visible = handles.distinct()
                val current = visible.firstOrNull() ?: return false
                return dispatchGalleryIntent(state, GalleryIntentOperation.ActivateHd(
                    current, CameraGalleryHDPreviewMode.LIST, visible,
                ))
            }

            override suspend fun exitHd(): Boolean {
                return dispatchGalleryIntent(state, GalleryIntentOperation.ExitHd)
            }
        }
    }

    private suspend fun dispatchGalleryIntent(
        state: GalleryIntentState,
        operation: GalleryIntentOperation,
    ): Boolean {
        val result = CompletableDeferred<Boolean>(scope.coroutineContext[Job])
        mailbox.send(Message.GalleryIntent(state, operation, result))
        return result.await()
    }

    private fun acceptsGalleryIntent(state: GalleryIntentState): Boolean {
        if (state.modeTransitionInProgress) return false
        return acceptsGalleryOwner(state)
    }

    private fun acceptsGalleryOwner(state: GalleryIntentState): Boolean {
        val phase = _snapshot.value.execution as? CameraExecutionState.GalleryReady ?: return false
        return CameraSessionFence.from(phase.session) == state.fence &&
            phase.catalog == state.catalog &&
            _gallerySession.value === state.gallery &&
            catalogRuntime.isCurrentPublished(state.catalog)
    }

    private fun acceptsViewportRevision(state: GalleryIntentState, revision: Long): Boolean =
        revision > state.lastSubmittedViewportRevision &&
            revision == state.latestRequestedViewportRevision

    private fun clearGalleryPublication() {
        _galleryIntents.value = null
        _gallerySession.value = null
        _galleryMode.value = CameraGalleryMode.THUMBNAILS
    }

    private fun emitRuntimeDiagnostics(
        previous: CameraRuntimeSnapshot,
        current: CameraRuntimeSnapshot,
        source: CameraRuntimeEvent,
    ) {
        if (previous.execution != current.execution) {
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = DiagnosticRuntimeEvent.RUNTIME_EXECUTION_TRANSITION,
                    context = telemetryContext(current),
                    owner = CameraRuntimeOwner.RUNTIME,
                    evidence = CameraRuntimeLogEvidence(outcome = CameraRuntimeOutcome.SUCCESS),
                    correlations = telemetryCorrelations(current.execution),
                ),
            )
        }
        when (source) {
            is CameraRuntimeEvent.DownloadAdmissionStarted -> emitRuntimeEvent(
                DiagnosticRuntimeEvent.MEDIA_ADMISSION_REQUESTED,
                current,
                CameraRuntimeOutcome.ACCEPTED,
                CameraRuntimeCorrelationIDs(
                    submissionID = CameraRuntimeCorrelationID.of(source.submissionID.toString()),
                ),
            )
            is CameraRuntimeEvent.DownloadChanged -> when (source.state) {
                is CameraDownloadState.Queued -> emitRuntimeEvent(
                    DiagnosticRuntimeEvent.MEDIA_ADMISSION_GRANTED,
                    current,
                    CameraRuntimeOutcome.ACCEPTED,
                    CameraRuntimeCorrelationIDs(
                        batchID = CameraRuntimeCorrelationID.of(source.state.batchID.toString()),
                    ),
                )
                is CameraDownloadState.Completed,
                is CameraDownloadState.Paused,
                is CameraDownloadState.Cancelled,
                is CameraDownloadState.Failed,
                -> {
                    if (previous.download == source.state) return
                    val batchID = when (val state = source.state) {
                        is CameraDownloadState.Completed -> state.batchID
                        is CameraDownloadState.Paused -> state.batchID
                        is CameraDownloadState.Cancelled -> state.batchID
                        is CameraDownloadState.Failed -> state.batchID
                        else -> error("unreachable")
                    }
                    emitRuntimeEvent(
                        DiagnosticRuntimeEvent.MEDIA_ADMISSION_RELEASED,
                        current,
                        CameraRuntimeOutcome.SUCCESS,
                        CameraRuntimeCorrelationIDs(batchID = CameraRuntimeCorrelationID.of(batchID.toString())),
                    )
                    if (source.state is CameraDownloadState.Cancelled) {
                        emitRuntimeEvent(
                            DiagnosticRuntimeEvent.USER_CANCELLED,
                            current,
                            CameraRuntimeOutcome.CANCELLED,
                            CameraRuntimeCorrelationIDs(batchID = CameraRuntimeCorrelationID.of(batchID.toString())),
                        )
                    }
                }
                else -> Unit
            }
            is CameraRuntimeEvent.TransportLost -> {
                val transport = source.failure.transport
                telemetry.emitSafely(
                    CameraRuntimeLogEvent.create(
                        event = DiagnosticRuntimeEvent.TRANSPORT_LOST,
                        context = telemetryContext(current),
                        owner = CameraRuntimeOwner.RUNTIME,
                        evidence = CameraRuntimeLogEvidence(
                            outcome = CameraRuntimeOutcome.FAILED,
                            transport = CameraRuntimeDiagnosticCode.of(source.identity.transport.name),
                            commandType = transport?.operation?.let(CameraRuntimeDiagnosticCode::of),
                            errorType = transport?.causeKind?.let(CameraRuntimeDiagnosticCode::of),
                        ),
                        correlations = CameraRuntimeCorrelationIDs(
                            commandID = transport?.commandID?.let {
                                CameraRuntimeCorrelationID.of(it.toString())
                            },
                        ),
                    ),
                )
            }
            is CameraRuntimeEvent.RecoveryChanged -> when (source.state) {
                is CameraRecoveryState.LocalCommitRecovering,
                is CameraRecoveryState.Reconnecting,
                -> emitRuntimeEvent(
                    DiagnosticRuntimeEvent.RECOVERY_STARTED,
                    current,
                    CameraRuntimeOutcome.ACCEPTED,
                    telemetryCorrelations(current.execution),
                )
                CameraRecoveryState.None -> if (previous.recovery != CameraRecoveryState.None &&
                    current.download is CameraDownloadState.Completed
                ) {
                    emitRuntimeEvent(
                        DiagnosticRuntimeEvent.RECOVERY_COMPLETED,
                        current,
                        CameraRuntimeOutcome.SUCCESS,
                        previous.recovery.telemetryCorrelations(),
                    )
                }
                is CameraRecoveryState.Failed -> emitRuntimeEvent(
                    DiagnosticRuntimeEvent.RECOVERY_FAILED,
                    current,
                    CameraRuntimeOutcome.FAILED,
                    CameraRuntimeCorrelationIDs(
                        batchID = CameraRuntimeCorrelationID.of(source.state.batchID.toString()),
                    ),
                )
                else -> Unit
            }
            else -> Unit
        }
    }

    private fun emitDownloadGalleryRequestSummary(batchID: UUID) {
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = DiagnosticRuntimeEvent.DOWNLOAD_GALLERY_REQUEST_SUMMARY,
                context = telemetryContext(snapshot.value),
                owner = CameraRuntimeOwner.RUNTIME,
                evidence = CameraRuntimeLogEvidence(
                    outcome = CameraRuntimeOutcome.SUCCESS,
                    requestedCount = downloadGalleryRequestedCount,
                    acceptedCount = downloadGalleryAcceptedCount,
                    rejectedCount = downloadGalleryRejectedCount,
                ),
                correlations = CameraRuntimeCorrelationIDs(
                    batchID = CameraRuntimeCorrelationID.of(batchID.toString()),
                ),
            ),
        )
    }

    private fun emitRuntimeEvent(
        event: DiagnosticRuntimeEvent,
        snapshot: CameraRuntimeSnapshot,
        outcome: CameraRuntimeOutcome,
        correlations: CameraRuntimeCorrelationIDs = CameraRuntimeCorrelationIDs(),
    ) {
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = event,
                context = telemetryContext(snapshot),
                owner = CameraRuntimeOwner.RUNTIME,
                evidence = CameraRuntimeLogEvidence(outcome = outcome),
                correlations = correlations,
            ),
        )
    }

    private fun telemetryContext(snapshot: CameraRuntimeSnapshot): CameraRuntimeTelemetryContext {
        val identity = when (val session = snapshot.session) {
            is CameraSessionState.TransportReady -> session.identity
            is CameraSessionState.Disconnecting -> session.identity
            is CameraSessionState.Failed -> session.identity
            else -> null
        }
        val sessionID = identity?.sessionID?.toString()
            ?: snapshot.connection?.connectionSessionID?.toString()
            ?: "none"
        val generation = identity?.generation ?: snapshot.connection?.generation ?: when (val session = snapshot.session) {
            is CameraSessionState.Connecting -> session.generation
            else -> 0L
        }
        return CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(sessionID),
            generation = generation,
            executionState = snapshot.execution.toDiagnosticExecutionState(),
        )
    }

    private fun telemetryCorrelations(execution: CameraExecutionState): CameraRuntimeCorrelationIDs = when (execution) {
        is CameraExecutionState.GalleryReady -> CameraRuntimeCorrelationIDs(
            catalogID = CameraRuntimeCorrelationID.of(execution.catalog.snapshotID.toString()),
        )
        is CameraExecutionState.QuickQuerying -> CameraRuntimeCorrelationIDs(
            queryID = CameraRuntimeCorrelationID.of(execution.queryID.toString()),
        )
        is CameraExecutionState.DownloadAdmitting -> CameraRuntimeCorrelationIDs(
            submissionID = CameraRuntimeCorrelationID.of(execution.submissionID.toString()),
        )
        is CameraExecutionState.Downloading -> CameraRuntimeCorrelationIDs(
            batchID = CameraRuntimeCorrelationID.of(execution.batchID.toString()),
        )
        is CameraExecutionState.Recovering -> CameraRuntimeCorrelationIDs(
            batchID = execution.batchID?.let { CameraRuntimeCorrelationID.of(it.toString()) },
        )
        else -> CameraRuntimeCorrelationIDs()
    }

    private fun CameraRecoveryState.telemetryCorrelations(): CameraRuntimeCorrelationIDs {
        val batchID = when (this) {
            is CameraRecoveryState.OfferAvailable -> batchID
            is CameraRecoveryState.LocalCommitRecovering -> batchID
            is CameraRecoveryState.CameraTransferRequired -> batchID
            is CameraRecoveryState.Reconnecting -> batchID
            is CameraRecoveryState.ResolvingMedia -> batchID
            is CameraRecoveryState.Resuming -> batchID
            is CameraRecoveryState.Discarded -> batchID
            is CameraRecoveryState.Failed -> batchID
            CameraRecoveryState.None -> null
        }
        return CameraRuntimeCorrelationIDs(
            batchID = batchID?.let { CameraRuntimeCorrelationID.of(it.toString()) },
        )
    }

    private fun CameraExecutionState.toDiagnosticExecutionState(): DiagnosticExecutionState = when (this) {
        CameraExecutionState.Idle -> DiagnosticExecutionState.IDLE
        is CameraExecutionState.Connecting -> DiagnosticExecutionState.CONNECTING
        is CameraExecutionState.SessionPrepared -> DiagnosticExecutionState.SESSION_PREPARED
        is CameraExecutionState.CatalogLoading -> DiagnosticExecutionState.CATALOG_LOADING
        is CameraExecutionState.GalleryReady -> DiagnosticExecutionState.GALLERY_READY
        is CameraExecutionState.QuickQuerying -> DiagnosticExecutionState.QUICK_QUERYING
        is CameraExecutionState.DownloadAdmitting -> DiagnosticExecutionState.DOWNLOAD_ADMITTING
        is CameraExecutionState.Downloading -> DiagnosticExecutionState.DOWNLOADING
        is CameraExecutionState.Recovering -> DiagnosticExecutionState.RECOVERING
        is CameraExecutionState.Terminating -> DiagnosticExecutionState.TERMINATING
        is CameraExecutionState.Failed -> DiagnosticExecutionState.FAILED
    }

    private suspend fun publish(event: CameraRuntimeEvent) {
        val reduced = CompletableDeferred<Unit>(scope.coroutineContext[Job])
        eventMailbox.send(EventMessage.RuntimeEvent(event, reduced))
        reduced.await()
    }

    private fun connectionAttemptIdentity(command: CameraRuntimeCommand): CameraSessionIdentity? {
        val cameraID = when (command) {
            is CameraRuntimeCommand.Connect -> command.cameraID
            CameraRuntimeCommand.PairAndConnect -> connectionAttemptCameraID ?: return null
            CameraRuntimeCommand.ConfirmPairingAndConnect -> connectionAttemptCameraID ?: return null
            else -> return null
        }
        return connectionAttemptIdentity?.takeIf { it.cameraID == cameraID }
    }

    private suspend fun connectMutation(cameraID: String): com.camtransfer.media.ActiveCameraSession {
        val attemptOpen = AtomicBoolean(true)
        val attemptIdentity = AtomicReference<CameraSessionIdentity?>(null)
        return try {
            mutation.connect(cameraID, CameraTransportKind.WIFI_PTP) { identity, execution ->
                attemptIdentity.compareAndSet(null, identity)
                val admitted = attemptOpen.get() && attemptIdentity.get() == identity
                eventMailbox.trySend(
                    EventMessage.RuntimeEvent(CameraRuntimeEvent.ConnectionExecutionChanged(execution, admitted)),
                ).getOrThrow()
            }
        } finally {
            attemptOpen.set(false)
            connectionAttemptIdentity = attemptIdentity.get()
        }
    }

    private fun previousCatalogIdentity(): CameraCatalogIdentity? = when (val catalog = _snapshot.value.catalog) {
        is CameraCatalogState.Validated -> catalog.identity
        is CameraCatalogState.PublishedGallerySnapshot -> catalog.identity
        is CameraCatalogState.FailedRecoverable -> catalog.previous
        else -> null
    }
}
