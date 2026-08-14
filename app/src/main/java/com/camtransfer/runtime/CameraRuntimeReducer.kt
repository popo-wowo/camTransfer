package com.camtransfer.runtime

import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.service.CameraConnectionIssue
import java.util.UUID

sealed interface CameraRuntimeEvent {
    data object PairingScanStarted : CameraRuntimeEvent
    data object PairingCleared : CameraRuntimeEvent
    data class ConnectionExecutionChanged(
        val execution: CameraConnectionExecutionSnapshot,
        val admitted: Boolean = false,
    ) : CameraRuntimeEvent
    data class SessionReady(val identity: CameraSessionIdentity) : CameraRuntimeEvent
    data class CatalogLoading(val identity: CameraSessionIdentity, val generation: Long) : CameraRuntimeEvent
    data class CatalogValidated(val session: CameraSessionIdentity, val identity: CameraCatalogIdentity) : CameraRuntimeEvent
    data class GalleryPublished(val identity: CameraCatalogIdentity, val sessionGeneration: Long) : CameraRuntimeEvent
    data class QuickQueryStarted(val session: CameraSessionIdentity, val queryID: UUID) : CameraRuntimeEvent
    data class DownloadAdmissionStarted(val submissionID: UUID) : CameraRuntimeEvent
    data class DownloadChanged(val state: CameraDownloadState) : CameraRuntimeEvent
    data class CatalogFailedRecoverable(
        val session: CameraSessionIdentity,
        val previous: CameraCatalogIdentity?,
    ) : CameraRuntimeEvent
    data class Disconnecting(val identity: CameraSessionIdentity) : CameraRuntimeEvent
    data class Disconnected(val identity: CameraSessionIdentity) : CameraRuntimeEvent
    data class TransportLost(
        val identity: CameraSessionIdentity,
        val issueID: UUID,
        val failure: CameraConnectionFailure,
    ) : CameraRuntimeEvent
    data class RecoveryChanged(val state: CameraRecoveryState) : CameraRuntimeEvent
    data object RecoverySessionCleared : CameraRuntimeEvent
    data class Failed(
        val identity: CameraSessionIdentity?,
        val issueID: UUID,
        val startupIssue: CameraConnectionIssue? = null,
        val newCommandAttempt: Boolean = false,
    ) : CameraRuntimeEvent
}

object CameraRuntimeReducer {
    fun reduce(
        current: CameraRuntimeSnapshot,
        event: CameraRuntimeEvent,
    ): CameraRuntimeSnapshot = when (event) {
        CameraRuntimeEvent.PairingScanStarted -> current.copy(
            execution = CameraExecutionState.Connecting((current.connection?.generation ?: 0L) + 1L),
            pairing = CameraPairingState.SCANNING,
            connection = null,
            foregroundExecution = ForegroundExecutionState.CONNECTING,
            issueID = null,
            startupIssue = null,
        )
        CameraRuntimeEvent.PairingCleared -> CameraRuntimeSnapshot.initial().copy(
            recovery = current.recovery,
        )
        is CameraRuntimeEvent.ConnectionExecutionChanged ->
            if (event.admitted && current.accepts(event.execution)) current.copy(
                execution = CameraExecutionState.Connecting(event.execution.generation),
                session = if (current.session is CameraSessionState.Idle ||
                    current.session is CameraSessionState.Failed ||
                    current.session is CameraSessionState.Connecting
                ) CameraSessionState.Connecting(event.execution.generation) else current.session,
                pairing = CameraPairingState.IDLE,
                connection = event.execution,
                catalog = if (current.connection?.connectionSessionID != event.execution.connectionSessionID) {
                    CameraCatalogState.Absent
                } else current.catalog,
                foregroundExecution = ForegroundExecutionState.CONNECTING,
                issueID = null,
                startupIssue = null,
            ) else current
        is CameraRuntimeEvent.SessionReady ->
            if (current.accepts(event.identity)) current.copy(
                execution = CameraExecutionState.SessionPrepared(event.identity),
                session = CameraSessionState.TransportReady(event.identity),
                pairing = CameraPairingState.IDLE,
                catalog = CameraCatalogState.Absent,
                foregroundExecution = ForegroundExecutionState.CONNECTED_DEVICE,
                issueID = null,
                startupIssue = null,
            ) else current
        is CameraRuntimeEvent.CatalogLoading ->
            if (current.hasCurrentSession(event.identity)) current.copy(
                execution = CameraExecutionState.CatalogLoading(event.identity, current.catalogIdentityOrNull()),
                catalog = CameraCatalogState.Loading(event.identity, event.generation),
            ) else current
        is CameraRuntimeEvent.CatalogValidated ->
            if (current.hasCurrentSession(event.session) && event.identity.belongsTo(event.session)) current.copy(catalog = CameraCatalogState.Validated(event.identity)) else current
        is CameraRuntimeEvent.GalleryPublished -> {
            val session = (current.session as? CameraSessionState.TransportReady)?.identity
            if (session != null && session.generation == event.sessionGeneration && event.identity.belongsTo(session)) current.copy(
                execution = CameraExecutionState.GalleryReady(session, event.identity),
                catalog = CameraCatalogState.PublishedGallerySnapshot(event.identity),
            ) else current
        }
        is CameraRuntimeEvent.QuickQueryStarted ->
            if (current.hasCurrentSession(event.session)) current.copy(
                execution = CameraExecutionState.QuickQuerying(event.session, event.queryID),
            ) else current
        is CameraRuntimeEvent.DownloadAdmissionStarted -> when (current.execution) {
            is CameraExecutionState.GalleryReady,
            is CameraExecutionState.QuickQuerying,
            is CameraExecutionState.Recovering,
            -> current.copy(execution = CameraExecutionState.DownloadAdmitting(event.submissionID))
            else -> current
        }
        is CameraRuntimeEvent.CatalogFailedRecoverable ->
            if (current.hasCurrentSession(event.session)) current.copy(
                execution = CameraExecutionState.SessionPrepared(event.session),
                catalog = CameraCatalogState.FailedRecoverable(event.session, event.previous),
            ) else current
        is CameraRuntimeEvent.DownloadChanged -> current.copy(
            execution = current.executionFor(event.state),
            download = event.state,
        )
        is CameraRuntimeEvent.Disconnecting ->
            if (current.hasCurrentSession(event.identity)) current.copy(
                execution = CameraExecutionState.Terminating("disconnect"),
                session = CameraSessionState.Disconnecting(event.identity),
                catalog = CameraCatalogState.Absent,
                foregroundExecution = ForegroundExecutionState.STOPPING,
            ) else current
        is CameraRuntimeEvent.Disconnected -> {
            val disconnecting = (current.session as? CameraSessionState.Disconnecting)?.identity
            if (disconnecting == event.identity) CameraRuntimeSnapshot.initial().copy(
                recovery = current.recovery,
            ) else current
        }
        is CameraRuntimeEvent.TransportLost ->
            if (current.accepts(event.identity)) current.copy(
                execution = CameraExecutionState.Failed(
                    CameraRuntimeFailure(event.failure.kind.name, event.failure.detail, event.identity),
                ),
                session = CameraSessionState.Failed(event.identity, event.issueID),
                catalog = CameraCatalogState.Absent,
                foregroundExecution = ForegroundExecutionState.NONE,
                issueID = event.issueID,
                startupIssue = null,
                connection = current.connection?.copy(
                    currentBarrier = event.failure.barrier,
                    firstFailure = event.failure,
                ),
            ) else current
        CameraRuntimeEvent.RecoverySessionCleared -> CameraRuntimeSnapshot.initial().copy(
            recovery = current.recovery,
            download = current.download,
        )
        is CameraRuntimeEvent.RecoveryChanged -> current.copy(
            execution = when (val state = event.state) {
                is CameraRecoveryState.LocalCommitRecovering ->
                    CameraExecutionState.Recovering(state.batchID, CameraRecoveryKind.LOCAL_COMMIT)
                is CameraRecoveryState.Reconnecting ->
                    CameraExecutionState.Recovering(state.batchID, CameraRecoveryKind.CAMERA_TRANSFER)
                is CameraRecoveryState.ResolvingMedia ->
                    CameraExecutionState.Recovering(state.batchID, CameraRecoveryKind.CAMERA_TRANSFER)
                is CameraRecoveryState.Resuming ->
                    CameraExecutionState.Recovering(state.batchID, CameraRecoveryKind.CAMERA_TRANSFER)
                CameraRecoveryState.None,
                is CameraRecoveryState.OfferAvailable,
                is CameraRecoveryState.CameraTransferRequired,
                is CameraRecoveryState.Discarded,
                is CameraRecoveryState.Failed,
                -> if (current.execution is CameraExecutionState.Recovering && current.session == CameraSessionState.Idle) {
                    CameraExecutionState.Idle
                } else current.execution
                else -> current.execution
            },
            recovery = event.state,
        )
        is CameraRuntimeEvent.Failed ->
            if ((event.identity == null && (current.session == CameraSessionState.Idle ||
                    current.session is CameraSessionState.Failed && event.newCommandAttempt)) ||
                (event.identity != null && current.accepts(event.identity))
            ) current.copy(
                execution = CameraExecutionState.Failed(
                    CameraRuntimeFailure(
                        code = event.startupIssue?.failure?.toString() ?: "RUNTIME_FAILED",
                        message = event.startupIssue?.detail ?: "Runtime command failed: ${event.issueID}",
                        session = event.identity,
                    ),
                ),
                session = CameraSessionState.Failed(event.identity, event.issueID),
                pairing = if (event.startupIssue?.step == com.camtransfer.service.CameraConnectionStep.PairingConfirmation) {
                    CameraPairingState.AWAITING_CONFIRMATION
                } else {
                    CameraPairingState.IDLE
                },
                foregroundExecution = ForegroundExecutionState.NONE,
                issueID = event.issueID,
                startupIssue = event.startupIssue,
            ) else current
    }
}

private fun CameraRuntimeSnapshot.catalogIdentityOrNull(): CameraCatalogIdentity? = when (val value = catalog) {
    is CameraCatalogState.Validated -> value.identity
    is CameraCatalogState.PublishedGallerySnapshot -> value.identity
    is CameraCatalogState.FailedRecoverable -> value.previous
    else -> null
}

private fun CameraRuntimeSnapshot.executionFor(state: CameraDownloadState): CameraExecutionState = when (state) {
    is CameraDownloadState.Queued -> CameraExecutionState.DownloadAdmitting(state.batchID)
    is CameraDownloadState.Active -> CameraExecutionState.Downloading(state.batchID)
    is CameraDownloadState.Stopping -> CameraExecutionState.Downloading(state.batchID)
    is CameraDownloadState.Recovering -> CameraExecutionState.Recovering(
        state.batchID,
        if (recovery is CameraRecoveryState.LocalCommitRecovering) {
            CameraRecoveryKind.LOCAL_COMMIT
        } else {
            CameraRecoveryKind.CAMERA_TRANSFER
        },
    )
    CameraDownloadState.Idle,
    is CameraDownloadState.Paused,
    is CameraDownloadState.Completed,
    is CameraDownloadState.Cancelled,
    is CameraDownloadState.Failed,
    -> {
        val readySession = session as? CameraSessionState.TransportReady
        val published = catalog as? CameraCatalogState.PublishedGallerySnapshot
        if (readySession != null && published != null && published.identity.belongsTo(readySession.identity)) {
            CameraExecutionState.GalleryReady(readySession.identity, published.identity)
        } else if (readySession != null) {
            CameraExecutionState.SessionPrepared(readySession.identity)
        } else {
            execution
        }
    }
}

private fun CameraRuntimeSnapshot.hasCurrentSession(identity: CameraSessionIdentity): Boolean =
    (session as? CameraSessionState.TransportReady)?.identity == identity

private fun CameraRuntimeSnapshot.accepts(identity: CameraSessionIdentity): Boolean =
    connection?.connectionSessionID == identity.sessionID &&
        connection.generation == identity.generation &&
        when (val value = session) {
            is CameraSessionState.Connecting -> value.generation == identity.generation
            is CameraSessionState.TransportReady -> value.identity == identity
            is CameraSessionState.Failed -> value.identity == identity
            else -> false
        }

private fun CameraRuntimeSnapshot.accepts(execution: CameraConnectionExecutionSnapshot): Boolean {
    val identity = when (val value = session) {
        is CameraSessionState.TransportReady -> value.identity
        is CameraSessionState.Disconnecting -> value.identity
        else -> null
    }
    if (identity != null) return identity.sessionID == execution.connectionSessionID && identity.generation == execution.generation
    return when (val value = session) {
        CameraSessionState.Idle -> true
        is CameraSessionState.Connecting -> value.generation == execution.generation
        is CameraSessionState.Failed -> {
            val failedGeneration = connection?.generation ?: value.identity?.generation ?: 0
            execution.generation > failedGeneration
        }
        else -> false
    }
}
