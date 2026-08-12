package com.camtransfer.runtime

import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import java.util.UUID

sealed interface CameraRuntimeEvent {
    data class ConnectionExecutionChanged(val execution: CameraConnectionExecutionSnapshot) : CameraRuntimeEvent
    data class SessionReady(val identity: CameraSessionIdentity) : CameraRuntimeEvent
    data class CatalogLoading(val identity: CameraSessionIdentity, val generation: Long) : CameraRuntimeEvent
    data class CatalogValidated(val session: CameraSessionIdentity, val identity: CameraCatalogIdentity) : CameraRuntimeEvent
    data class GalleryPublished(val identity: CameraCatalogIdentity, val sessionGeneration: Long) : CameraRuntimeEvent
    data class DownloadChanged(val state: CameraDownloadState) : CameraRuntimeEvent
    data class Disconnecting(val identity: CameraSessionIdentity?) : CameraRuntimeEvent
    data object Disconnected : CameraRuntimeEvent
    data class RecoveryChanged(val state: CameraRecoveryState) : CameraRuntimeEvent
    data class Failed(val identity: CameraSessionIdentity?, val issueID: UUID) : CameraRuntimeEvent
}

object CameraRuntimeReducer {
    fun reduce(
        current: CameraRuntimeSnapshot,
        event: CameraRuntimeEvent,
    ): CameraRuntimeSnapshot = when (event) {
        is CameraRuntimeEvent.ConnectionExecutionChanged ->
            if (current.accepts(event.execution)) current.copy(
                session = if (current.session is CameraSessionState.Idle ||
                    current.session is CameraSessionState.Failed ||
                    current.session is CameraSessionState.Connecting
                ) CameraSessionState.Connecting(event.execution.generation) else current.session,
                connection = event.execution,
                catalog = if (current.connection?.connectionSessionID != event.execution.connectionSessionID) {
                    CameraCatalogState.Absent
                } else current.catalog,
                foregroundExecution = ForegroundExecutionState.CONNECTING,
                issueID = null,
            ) else current
        is CameraRuntimeEvent.SessionReady -> current.copy(
            session = CameraSessionState.TransportReady(event.identity),
            catalog = CameraCatalogState.Absent,
            foregroundExecution = ForegroundExecutionState.CONNECTED_DEVICE,
            issueID = null,
        )
        is CameraRuntimeEvent.CatalogLoading ->
            if (current.hasCurrentSession(event.identity)) current.copy(catalog = CameraCatalogState.Loading(event.identity, event.generation)) else current
        is CameraRuntimeEvent.CatalogValidated ->
            if (current.hasCurrentSession(event.session) && event.identity.belongsTo(event.session)) current.copy(catalog = CameraCatalogState.Validated(event.identity)) else current
        is CameraRuntimeEvent.GalleryPublished -> {
            val session = (current.session as? CameraSessionState.TransportReady)?.identity
            if (session != null && session.generation == event.sessionGeneration && event.identity.belongsTo(session)) current.copy(catalog = CameraCatalogState.PublishedGallerySnapshot(event.identity)) else current
        }
        is CameraRuntimeEvent.DownloadChanged -> current.copy(download = event.state)
        is CameraRuntimeEvent.Disconnecting -> current.copy(
            session = CameraSessionState.Disconnecting(event.identity),
            catalog = CameraCatalogState.Absent,
            foregroundExecution = ForegroundExecutionState.STOPPING,
        )
        CameraRuntimeEvent.Disconnected -> CameraRuntimeSnapshot.initial().copy(
            recovery = current.recovery,
        )
        is CameraRuntimeEvent.RecoveryChanged -> current.copy(recovery = event.state)
        is CameraRuntimeEvent.Failed -> current.copy(
            session = CameraSessionState.Failed(event.identity, event.issueID),
            foregroundExecution = ForegroundExecutionState.NONE,
            issueID = event.issueID,
        )
    }
}

private fun CameraRuntimeSnapshot.hasCurrentSession(identity: CameraSessionIdentity): Boolean =
    (session as? CameraSessionState.TransportReady)?.identity == identity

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
