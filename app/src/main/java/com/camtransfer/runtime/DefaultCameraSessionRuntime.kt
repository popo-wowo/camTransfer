package com.camtransfer.runtime

import com.camtransfer.catalog.CameraCatalogRuntime
import com.camtransfer.catalog.CatalogCandidateKind
import com.camtransfer.download.CameraDownloadRuntime
import com.camtransfer.download.DownloadBatchOrigin
import com.camtransfer.download.DownloadBatchRequest
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadItemRequest
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.download.DownloadRuntimeState
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadStopDisposition
import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.RuntimeCommandAdmission
import com.camtransfer.persistence.RuntimeJournal
import com.camtransfer.quickdownload.QuickDownloadUseCase
import com.camtransfer.service.CameraPairingIssueException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object CameraRuntimeMediaKey {
    fun forMedia(media: CameraMediaReference): String =
        DownloadRecoveryPolicy.stableMediaKey(media.identity)
            ?: "session:${media.locator.sessionID}:${media.locator.objectHandle}"
}

class DefaultCameraSessionRuntime(
    private val journal: RuntimeJournal,
    private val mutation: SessionMutationCoordinator,
    private val sink: DownloadSink,
    private val pairNewCamera: suspend () -> String = {
        error("camera pairing is not configured")
    },
    private val confirmPairing: suspend () -> String = {
        error("camera pairing confirmation is not configured")
    },
    private val catalogRuntime: CameraCatalogRuntime = CameraCatalogRuntime(),
    private val downloadRuntime: CameraDownloadRuntime = CameraDownloadRuntime(journal),
    private val quickDownload: QuickDownloadUseCase = QuickDownloadUseCase(journal),
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : CameraSessionRuntime, ActiveSessionChildren {
    private sealed interface Message {
        data class Submission(
            val envelope: CameraRuntimeCommandEnvelope,
            val result: CompletableDeferred<CameraRuntimeCommandResult>,
        ) : Message

        data class DownloadStarted(val batchID: UUID) : Message
        data class DownloadTerminal(
            val batchID: UUID,
            val state: DownloadRuntimeState,
            val completionPolicy: DownloadCompletionPolicy,
            val recovery: Boolean,
            val reloadGalleryAfterCompletion: Boolean,
            val previousGallery: CameraCatalogIdentity?,
        ) : Message

        data class RecoveryOfferFound(val batchID: UUID) : Message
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
    private val _gallerySession = MutableStateFlow<CameraGallerySession?>(null)
    override val gallerySession: StateFlow<CameraGallerySession?> = _gallerySession.asStateFlow()
    private var activeDownloadJob: Job? = null
    private var activeDownloadBatchID: UUID? = null
    private var connectionAttemptCameraID: String? = null
    private var connectionAttemptIdentity: CameraSessionIdentity? = null
    private var catalogAttemptPrevious: CameraCatalogIdentity? = null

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
        val result = CompletableDeferred<CameraRuntimeCommandResult>()
        mailbox.send(Message.Submission(envelope, result))
        val completed = result.await()
        val fence = CompletableDeferred<Unit>()
        eventMailbox.send(EventMessage.Fence(fence))
        fence.await()
        return completed
    }

    override suspend fun cancelAndJoin(identity: CameraSessionIdentity) {
        activeDownloadBatchID?.let { batchID ->
            downloadRuntime.requestStop(batchID, DownloadStopDisposition.PAUSE)
            activeDownloadJob?.cancelAndJoin()
            publishDownloadRuntimeState(batchID)
            activeDownloadJob = null
            activeDownloadBatchID = null
        }
        _gallerySession.value = null
        catalogRuntime.clearSession(identity)
    }

    override fun close() {
        mailbox.close()
        eventMailbox.close()
        scope.cancel()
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
                if (_snapshot.value.recovery == CameraRecoveryState.None) {
                    publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.OfferAvailable(message.batchID)))
                }
            }
        }
    }

    private fun handleEvent(message: EventMessage) {
        when (message) {
            is EventMessage.RuntimeEvent -> {
                _snapshot.value = CameraRuntimeReducer.reduce(_snapshot.value, message.event)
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
            when (envelope.command) {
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
                    publish(
                        CameraRuntimeEvent.CatalogFailedRecoverable(
                            session = session,
                            previous = catalogAttemptPrevious,
                        ),
                    )
                }
                is CameraRuntimeCommand.StartQuickDownload -> mutation.currentSession()?.identity?.let { session ->
                    publish(
                        CameraRuntimeEvent.CatalogFailedRecoverable(
                            session = session,
                            previous = catalogAttemptPrevious,
                        ),
                    )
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

    private suspend fun execute(command: CameraRuntimeCommand): String? = when (command) {
        CameraRuntimeCommand.PairAndConnect -> {
            val cameraID = pairNewCamera()
            connect(CameraRuntimeCommand.Connect(cameraID))
        }
        CameraRuntimeCommand.ConfirmPairingAndConnect -> {
            val cameraID = confirmPairing()
            connect(CameraRuntimeCommand.Connect(cameraID))
        }
        is CameraRuntimeCommand.Connect -> connect(command)
        is CameraRuntimeCommand.Disconnect -> disconnect(command)
        is CameraRuntimeCommand.LoadGallery -> loadGallery(command)
        is CameraRuntimeCommand.StartManualDownload -> startManualDownload(command)
        is CameraRuntimeCommand.StartQuickDownload -> startQuickDownload(command)
        is CameraRuntimeCommand.PauseDownload -> pauseDownload(command.batchID)
        is CameraRuntimeCommand.CancelDownload -> cancelDownload(command.batchID)
        is CameraRuntimeCommand.ConfirmRecovery -> confirmRecovery(command.batchID)
        is CameraRuntimeCommand.DiscardRecovery -> discardRecovery(command)
    }

    private suspend fun connect(command: CameraRuntimeCommand.Connect): String {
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
        catalogAttemptPrevious = previous
        val nextCatalogGeneration =
            (catalogRuntime.validatedCandidate.value?.identity?.catalogGeneration ?: 0) + 1
        publish(CameraRuntimeEvent.CatalogLoading(session.identity, nextCatalogGeneration))
        val candidate = catalogRuntime.query(session.catalogGateway, command.queryFingerprint)
        publish(CameraRuntimeEvent.CatalogValidated(session.identity, candidate.identity))
        val published = catalogRuntime.installGallerySnapshot(candidate)
        _gallerySession.value = CameraGallerySession(
            snapshot = published,
            gateway = session.galleryGateway,
            isCurrentCatalog = catalogRuntime::isCurrentPublished,
            requestDisconnect = { reason ->
                scope.launch {
                    send(
                        CameraRuntimeCommandEnvelope(
                            commandID = UUID.randomUUID(),
                            idempotencyKey = "gallery-exit:${published.identity.snapshotID}",
                            payloadFingerprint = reason.ifBlank { "gallery-exit" },
                            command = CameraRuntimeCommand.Disconnect(reason),
                        ),
                    )
                }
            },
        )
        publish(CameraRuntimeEvent.GalleryPublished(published.identity, session.identity.generation))
        return published.identity.snapshotID.toString()
    }

    private suspend fun startManualDownload(
        command: CameraRuntimeCommand.StartManualDownload,
    ): String {
        check(activeDownloadJob == null) { "another download batch is active" }
        val session = requireNotNull(mutation.currentSession()) { "camera session is not connected" }
        val gallery = requireNotNull(catalogRuntime.publishedGallery.value) { "Gallery is not published" }
        val mediaByKey = gallery.media.associateBy(CameraRuntimeMediaKey::forMedia)
        val selected = command.mediaKeys.map { key ->
            requireNotNull(mediaByKey[key]) { "download media key is not in the current Gallery: $key" }
        }
        val request = DownloadBatchRequest(
            batchID = command.batchID,
            origin = DownloadBatchOrigin.GALLERY_MANUAL,
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
            entitlementLeaseID = "manual:${command.batchID}",
            items = selected.map { DownloadItemRequest(it, command.mode) },
        )
        return launchDownload(
            batchID = command.batchID,
            completionPolicy = request.completionPolicy,
            recovery = false,
            reloadGalleryAfterCompletion = false,
            previousGallery = null,
        ) { onAccepted ->
            downloadRuntime.execute(session.downloadGateway, request, sink, onAccepted)
        }.toString()
    }

    private suspend fun startQuickDownload(
        command: CameraRuntimeCommand.StartQuickDownload,
    ): String {
        check(activeDownloadJob == null) { "another download batch is active" }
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
                it?.let { identity -> catalogRuntime.revokePublishedGallery(identity) }
                val nextGeneration =
                    (catalogRuntime.validatedCandidate.value?.identity?.catalogGeneration ?: 0) + 1
                _gallerySession.value = null
                publish(CameraRuntimeEvent.CatalogLoading(session.identity, nextGeneration))
            }
        } else {
            null
        }
        val selection = quickDownload.select(
            catalogRuntime = catalogRuntime,
            gateway = session.catalogGateway,
            rule = command.rule,
            queryFingerprint = "quick:${command.batchID}:${command.rule.hashCode()}",
        )
        if (selection.media.isEmpty()) {
            routeQuickDownloadCompletion(
                command.batchID,
                command.completionPolicy,
                "no-match",
                previousGallery,
            )
            return "no-match:${command.batchID}"
        }
        val request = DownloadBatchRequest(
            batchID = command.batchID,
            origin = DownloadBatchOrigin.QUICK_DOWNLOAD,
            completionPolicy = command.completionPolicy,
            entitlementLeaseID = "quick:${command.batchID}",
            items = selection.media.map { DownloadItemRequest(it, command.mode) },
        )
        return launchDownload(
            batchID = command.batchID,
            completionPolicy = request.completionPolicy,
            recovery = false,
            reloadGalleryAfterCompletion = true,
            previousGallery = previousGallery,
        ) { onAccepted ->
            downloadRuntime.execute(session.downloadGateway, request, sink, onAccepted)
        }.toString()
    }

    private suspend fun pauseDownload(batchID: UUID): String {
        require(activeDownloadBatchID == batchID) { "download batch is not active" }
        check(downloadRuntime.requestStop(batchID, DownloadStopDisposition.PAUSE))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Stopping(batchID)))
        activeDownloadJob?.cancelAndJoin()
        publishDownloadRuntimeState(batchID)
        activeDownloadJob = null
        activeDownloadBatchID = null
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
        return batchID.toString()
    }

    private suspend fun confirmRecovery(batchID: UUID): String {
        check(activeDownloadJob == null) { "another download batch is active" }
        val batch = requireNotNull(journal.findRecoverableBatch()) { "recovery offer no longer exists" }
        require(batch.batchID == batchID) { "recovery batch does not match the current offer" }
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Reconnecting(batchID)))
        prepareForNewConnection("recovery-new-session")
        connectionAttemptCameraID = batch.cameraID
        val session = connectMutation(batch.cameraID)
        catalogRuntime.beginSession(session.identity)
        publish(CameraRuntimeEvent.SessionReady(session.identity))
        connectionAttemptCameraID = null
        connectionAttemptIdentity = null
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.ResolvingMedia(batchID)))
        val candidate = catalogRuntime.query(
            session.catalogGateway,
            "recovery:$batchID",
            CatalogCandidateKind.EPHEMERAL,
        )
        val mediaByStableKey = candidate.media.mapNotNull { media ->
            DownloadRecoveryPolicy.stableMediaKey(media.identity)?.let { it to media }
        }.toMap()
        val completionPolicy = DownloadCompletionPolicy.valueOf(batch.completionPolicy)
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Resuming(batchID)))
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Recovering(batchID)))
        launchDownload(
            batchID,
            completionPolicy,
            recovery = true,
            reloadGalleryAfterCompletion = false,
            previousGallery = null,
        ) { onAccepted ->
            downloadRuntime.resume(session.downloadGateway, batch, mediaByStableKey, sink, onAccepted)
        }
        return batchID.toString()
    }

    private suspend fun launchDownload(
        batchID: UUID,
        completionPolicy: DownloadCompletionPolicy,
        recovery: Boolean,
        reloadGalleryAfterCompletion: Boolean,
        previousGallery: CameraCatalogIdentity?,
        block: suspend (suspend (UUID) -> Unit) -> UUID,
    ): UUID {
        val accepted = CompletableDeferred<UUID>()
        activeDownloadBatchID = batchID
        activeDownloadJob = scope.launch {
            try {
                val completedBatchID = block { acceptedBatchID ->
                    accepted.complete(acceptedBatchID)
                    mailbox.send(Message.DownloadStarted(acceptedBatchID))
                }
                mailbox.send(
                    Message.DownloadTerminal(
                        completedBatchID,
                        downloadRuntime.state.value,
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

    private suspend fun finishDownload(message: Message.DownloadTerminal) {
        if (activeDownloadBatchID != message.batchID && activeDownloadBatchID != null) return
        publishDownloadRuntimeState(message.batchID, message.state)
        activeDownloadJob = null
        activeDownloadBatchID = null
        if (message.state is DownloadRuntimeState.Completed) {
            if (message.recovery) publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.None))
            when (message.completionPolicy) {
                DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY -> {
                    if (message.reloadGalleryAfterCompletion || catalogRuntime.publishedGallery.value == null) {
                        reloadGalleryRecoverably(message.batchID, message.previousGallery)
                    }
                }
                DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION ->
                    disconnect(CameraRuntimeCommand.Disconnect("download-complete"))
            }
        } else if (message.recovery && message.state is DownloadRuntimeState.Failed) {
            publish(
                CameraRuntimeEvent.RecoveryChanged(
                    CameraRecoveryState.Failed(message.batchID, "recovery download failed"),
                ),
            )
        }
    }

    private suspend fun routeQuickDownloadCompletion(
        batchID: UUID,
        completionPolicy: DownloadCompletionPolicy,
        reason: String,
        previousGallery: CameraCatalogIdentity?,
    ) {
        when (completionPolicy) {
            DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY ->
                reloadGalleryRecoverably(batchID, previousGallery, reason)
            DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION ->
                disconnect(CameraRuntimeCommand.Disconnect("quick-download-$reason"))
        }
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
        val current = requireNotNull(mutation.currentSession()?.identity) { "camera session is not connected" }
        publish(CameraRuntimeEvent.Disconnecting(current))
        _gallerySession.value = null
        catalogRuntime.clearSession(current)
        mutation.disconnect(command.reason)
        publish(CameraRuntimeEvent.Disconnected(current))
        return "disconnected"
    }

    private suspend fun prepareForNewConnection(reason: String) {
        val current = mutation.currentSession()?.identity ?: return
        publish(CameraRuntimeEvent.Disconnecting(current))
        _gallerySession.value = null
        catalogRuntime.clearSession(current)
        mutation.disconnect(reason)
        publish(CameraRuntimeEvent.Disconnected(current))
    }

    private suspend fun discardRecovery(command: CameraRuntimeCommand.DiscardRecovery): String {
        check(downloadRuntime.discard(command.batchID, sink)) { "recoverable batch does not exist" }
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Discarded(command.batchID)))
        return command.batchID.toString()
    }

    private suspend fun publish(event: CameraRuntimeEvent) {
        val reduced = CompletableDeferred<Unit>()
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
