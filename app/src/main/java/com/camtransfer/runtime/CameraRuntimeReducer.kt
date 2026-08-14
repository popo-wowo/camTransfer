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
                session = CameraSessionState.TransportReady(event.identity),
                pairing = CameraPairingState.IDLE,
                catalog = CameraCatalogState.Absent,
                foregroundExecution = ForegroundExecutionState.CONNECTED_DEVICE,
                issueID = null,
                startupIssue = null,
            ) else current
        is CameraRuntimeEvent.CatalogLoading ->
            if (current.hasCurrentSession(event.identity)) current.copy(catalog = CameraCatalogState.Loading(event.identity, event.generation)) else current
        is CameraRuntimeEvent.CatalogValidated ->
            if (current.hasCurrentSession(event.session) && event.identity.belongsTo(event.session)) current.copy(catalog = CameraCatalogState.Validated(event.identity)) else current
        is CameraRuntimeEvent.GalleryPublished -> {
            val session = (current.session as? CameraSessionState.TransportReady)?.identity
            if (session != null && session.generation == event.sessionGeneration && event.identity.belongsTo(session)) current.copy(catalog = CameraCatalogState.PublishedGallerySnapshot(event.identity)) else current
        }
        is CameraRuntimeEvent.CatalogFailedRecoverable ->
            if (current.hasCurrentSession(event.session)) current.copy(
                catalog = CameraCatalogState.FailedRecoverable(event.session, event.previous),
            ) else current
        is CameraRuntimeEvent.DownloadChanged -> current.copy(download = event.state)
        is CameraRuntimeEvent.Disconnecting ->
            if (current.hasCurrentSession(event.identity)) current.copy(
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
        is CameraRuntimeEvent.RecoveryChanged -> current.copy(recovery = event.state)
        is CameraRuntimeEvent.Failed ->
            if ((event.identity == null && (current.session == CameraSessionState.Idle ||
                    current.session is CameraSessionState.Failed && event.newCommandAttempt)) ||
                (event.identity != null && current.accepts(event.identity))
            ) current.copy(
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
