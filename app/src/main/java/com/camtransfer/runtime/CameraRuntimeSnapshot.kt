package com.camtransfer.runtime

import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.service.CameraConnectionIssue
import java.util.UUID

sealed interface CameraSessionState {
    data object Idle : CameraSessionState
    data class Connecting(val generation: Long) : CameraSessionState
    data class TransportReady(val identity: CameraSessionIdentity) : CameraSessionState
    data class Disconnecting(val identity: CameraSessionIdentity?) : CameraSessionState
    data class Failed(
        val identity: CameraSessionIdentity?,
        val issueID: UUID,
    ) : CameraSessionState
}

enum class CameraPairingState {
    IDLE,
    SCANNING,
    AWAITING_CONFIRMATION,
}

enum class CameraRecoveryKind {
    LOCAL_COMMIT,
    CAMERA_TRANSFER,
}

sealed interface CameraExecutionState {
    data object Idle : CameraExecutionState
    data class Connecting(val attemptGeneration: Long) : CameraExecutionState
    data class SessionPrepared(val session: CameraSessionIdentity) : CameraExecutionState
    data class CatalogLoading(
        val session: CameraSessionIdentity,
        val previous: CameraCatalogIdentity?,
    ) : CameraExecutionState
    data class GalleryReady(
        val session: CameraSessionIdentity,
        val catalog: CameraCatalogIdentity,
    ) : CameraExecutionState
    data class QuickQuerying(
        val session: CameraSessionIdentity,
        val queryID: UUID,
    ) : CameraExecutionState
    data class DownloadAdmitting(val submissionID: UUID) : CameraExecutionState
    data class Downloading(val batchID: UUID) : CameraExecutionState
    data class Recovering(
        val batchID: UUID?,
        val kind: CameraRecoveryKind,
    ) : CameraExecutionState
    data class Terminating(val reason: String) : CameraExecutionState
    data class Failed(val failure: CameraRuntimeFailure) : CameraExecutionState
}

sealed interface CameraCatalogState {
    data object Absent : CameraCatalogState
    data class Loading(
        val session: CameraSessionIdentity,
        val catalogGeneration: Long,
    ) : CameraCatalogState

    data class Validated(
        val identity: CameraCatalogIdentity,
    ) : CameraCatalogState

    data class PublishedGallerySnapshot(
        val identity: CameraCatalogIdentity,
    ) : CameraCatalogState

    data class FailedRecoverable(
        val session: CameraSessionIdentity,
        val previous: CameraCatalogIdentity?,
    ) : CameraCatalogState
}

sealed interface CameraDownloadState {
    data object Idle : CameraDownloadState
    data class Queued(val batchID: UUID) : CameraDownloadState
    data class Active(val batchID: UUID) : CameraDownloadState
    data class Stopping(val batchID: UUID) : CameraDownloadState
    data class Paused(val batchID: UUID) : CameraDownloadState
    data class Recovering(val batchID: UUID) : CameraDownloadState
    data class Completed(val batchID: UUID) : CameraDownloadState
    data class Cancelled(val batchID: UUID) : CameraDownloadState
    data class Failed(val batchID: UUID, val recoverable: Boolean) : CameraDownloadState

    val ownsExclusiveMediaLane: Boolean
        get() = this is Queued || this is Active || this is Stopping || this is Recovering
}

sealed interface LocalProofingState {
    data object Inactive : LocalProofingState
}

sealed interface CameraRecoveryState {
    data object None : CameraRecoveryState
    data class OfferAvailable(val batchID: UUID) : CameraRecoveryState
    data class LocalCommitRecovering(val batchID: UUID) : CameraRecoveryState
    data class CameraTransferRequired(val batchID: UUID, val canIdentifyMedia: Boolean = true) : CameraRecoveryState
    data class Reconnecting(val batchID: UUID) : CameraRecoveryState
    data class ResolvingMedia(val batchID: UUID) : CameraRecoveryState
    data class Resuming(val batchID: UUID) : CameraRecoveryState
    data class Discarded(val batchID: UUID) : CameraRecoveryState
    data class Failed(val batchID: UUID, val reason: String) : CameraRecoveryState
}

enum class ForegroundExecutionState {
    NONE,
    CONNECTING,
    CONNECTED_DEVICE,
    STOPPING,
}

data class CameraRuntimeSnapshot(
    val execution: CameraExecutionState = CameraExecutionState.Idle,
    val session: CameraSessionState,
    val pairing: CameraPairingState,
    val connection: CameraConnectionExecutionSnapshot?,
    val catalog: CameraCatalogState,
    val download: CameraDownloadState,
    val proofing: LocalProofingState,
    val recovery: CameraRecoveryState,
    val foregroundExecution: ForegroundExecutionState,
    val issueID: UUID?,
    val startupIssue: CameraConnectionIssue?,
) {
    val galleryReady: Boolean
        get() = execution is CameraExecutionState.GalleryReady

    companion object {
        fun initial(): CameraRuntimeSnapshot = CameraRuntimeSnapshot(
            execution = CameraExecutionState.Idle,
            session = CameraSessionState.Idle,
            pairing = CameraPairingState.IDLE,
            connection = null,
            catalog = CameraCatalogState.Absent,
            download = CameraDownloadState.Idle,
            proofing = LocalProofingState.Inactive,
            recovery = CameraRecoveryState.None,
            foregroundExecution = ForegroundExecutionState.NONE,
            issueID = null,
            startupIssue = null,
        )
    }
}

internal fun CameraRuntimeSnapshot.pendingRecoveryBatch(): UUID? = when (val state = recovery) {
    is CameraRecoveryState.OfferAvailable -> state.batchID
    is CameraRecoveryState.CameraTransferRequired -> state.batchID
    is CameraRecoveryState.LocalCommitRecovering -> state.batchID
    is CameraRecoveryState.Failed -> state.batchID
    CameraRecoveryState.None -> when (val transfer = download) {
        is CameraDownloadState.Paused -> transfer.batchID
        is CameraDownloadState.Failed -> transfer.batchID.takeIf { transfer.recoverable }
        else -> null
    }
    else -> null
}
