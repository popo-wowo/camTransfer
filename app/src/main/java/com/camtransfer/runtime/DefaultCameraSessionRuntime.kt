package com.camtransfer.runtime

import com.camtransfer.catalog.CameraCatalogRuntime
import com.camtransfer.download.CameraDownloadRuntime
import com.camtransfer.download.DownloadBatchOrigin
import com.camtransfer.download.DownloadBatchRequest
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadItemRequest
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.persistence.RuntimeCommandAdmission
import com.camtransfer.persistence.RuntimeJournal
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private val catalogRuntime: CameraCatalogRuntime = CameraCatalogRuntime(),
    private val downloadRuntime: CameraDownloadRuntime = CameraDownloadRuntime(journal),
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : CameraSessionRuntime, ActiveSessionChildren {
    private data class Submission(
        val envelope: CameraRuntimeCommandEnvelope,
        val result: CompletableDeferred<CameraRuntimeCommandResult>,
    )

    private val mailbox = Channel<Submission>(Channel.UNLIMITED)
    private val _snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
    override val snapshot: StateFlow<CameraRuntimeSnapshot> = _snapshot.asStateFlow()
    private val _gallerySession = MutableStateFlow<CameraGallerySession?>(null)
    override val gallerySession: StateFlow<CameraGallerySession?> = _gallerySession.asStateFlow()

    init {
        mutation.installChildrenOwner(this)
        scope.launch {
            for (submission in mailbox) {
                submission.result.complete(process(submission.envelope))
            }
        }
    }

    override suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult {
        val result = CompletableDeferred<CameraRuntimeCommandResult>()
        mailbox.send(Submission(envelope, result))
        return result.await()
    }

    override suspend fun cancelAndJoin(identity: CameraSessionIdentity) {
        _gallerySession.value = null
        catalogRuntime.clearSession(identity)
    }

    override fun close() {
        mailbox.close()
        scope.cancel()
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
            publish(CameraRuntimeEvent.Failed(mutation.currentSession()?.identity, issueID))
            journal.completeCommand(envelope.commandID, "failed:$issueID", clock())
            CameraRuntimeCommandResult.Failed(envelope.commandID, issueID, error)
        }
    }

    private suspend fun execute(command: CameraRuntimeCommand): String? = when (command) {
        CameraRuntimeCommand.PairAndConnect -> {
            val cameraID = pairNewCamera()
            connect(CameraRuntimeCommand.Connect(cameraID))
        }
        is CameraRuntimeCommand.Connect -> connect(command)
        is CameraRuntimeCommand.Disconnect -> disconnect(command)
        is CameraRuntimeCommand.LoadGallery -> loadGallery(command)
        is CameraRuntimeCommand.StartManualDownload -> startManualDownload(command)
        is CameraRuntimeCommand.PauseDownload -> error("pause is handled at the active download safe boundary")
        is CameraRuntimeCommand.CancelDownload -> error("cancel is handled at the active download safe boundary")
        is CameraRuntimeCommand.ConfirmRecovery -> error("recovery confirmation requires a recovery offer")
        is CameraRuntimeCommand.DiscardRecovery -> discardRecovery(command)
    }

    private suspend fun connect(command: CameraRuntimeCommand.Connect): String {
        val nextGeneration = (mutation.currentSession()?.identity?.generation ?: 0) + 1
        publish(CameraRuntimeEvent.SessionConnecting(nextGeneration))
        val session = mutation.connect(command.cameraID, CameraTransportKind.WIFI_PTP)
        catalogRuntime.beginSession(session.identity)
        publish(CameraRuntimeEvent.SessionReady(session.identity))
        return session.identity.sessionID.toString()
    }

    private suspend fun loadGallery(command: CameraRuntimeCommand.LoadGallery): String {
        val session = requireNotNull(mutation.currentSession()) { "camera session is not connected" }
        val nextCatalogGeneration =
            (catalogRuntime.validatedCandidate.value?.identity?.catalogGeneration ?: 0) + 1
        publish(CameraRuntimeEvent.CatalogLoading(session.identity, nextCatalogGeneration))
        val candidate = catalogRuntime.query(session.catalogGateway, command.queryFingerprint)
        publish(CameraRuntimeEvent.CatalogValidated(candidate.identity))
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
        publish(CameraRuntimeEvent.GalleryPublished(published.identity))
        return published.identity.snapshotID.toString()
    }

    private suspend fun startManualDownload(
        command: CameraRuntimeCommand.StartManualDownload,
    ): String {
        val session = requireNotNull(mutation.currentSession()) { "camera session is not connected" }
        val gallery = requireNotNull(catalogRuntime.publishedGallery.value) { "Gallery is not published" }
        val mediaByKey = gallery.media.associateBy(CameraRuntimeMediaKey::forMedia)
        val selected = command.mediaKeys.map { key ->
            requireNotNull(mediaByKey[key]) { "download media key is not in the current Gallery: $key" }
        }
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Queued(command.batchID)))
        downloadRuntime.execute(
            gateway = session.downloadGateway,
            request = DownloadBatchRequest(
                batchID = command.batchID,
                origin = DownloadBatchOrigin.GALLERY_MANUAL,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                entitlementLeaseID = "manual:${command.batchID}",
                items = selected.map { DownloadItemRequest(it, DownloadTransferMode.ORIGINAL) },
            ),
            sink = sink,
        )
        publish(CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Completed(command.batchID)))
        return command.batchID.toString()
    }

    private suspend fun disconnect(command: CameraRuntimeCommand.Disconnect): String {
        val current = mutation.currentSession()?.identity
        publish(CameraRuntimeEvent.Disconnecting(current))
        _gallerySession.value = null
        current?.let { catalogRuntime.clearSession(it) }
        mutation.disconnect(command.reason)
        publish(CameraRuntimeEvent.Disconnected)
        return "disconnected"
    }

    private suspend fun discardRecovery(command: CameraRuntimeCommand.DiscardRecovery): String {
        check(journal.discardRecoverableBatch(command.batchID)) { "recoverable batch does not exist" }
        publish(CameraRuntimeEvent.RecoveryChanged(CameraRecoveryState.Discarded(command.batchID)))
        return command.batchID.toString()
    }

    private fun publish(event: CameraRuntimeEvent) {
        _snapshot.value = CameraRuntimeReducer.reduce(_snapshot.value, event)
    }
}
