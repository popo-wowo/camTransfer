package com.camtransfer.runtime

import java.util.UUID

sealed interface CameraRuntimeEvent {
    data class SessionConnecting(val generation: Long) : CameraRuntimeEvent
    data class SessionReady(val identity: CameraSessionIdentity) : CameraRuntimeEvent
    data class CatalogLoading(val identity: CameraSessionIdentity, val generation: Long) : CameraRuntimeEvent
    data class CatalogValidated(val identity: CameraCatalogIdentity) : CameraRuntimeEvent
    data class GalleryPublished(val identity: CameraCatalogIdentity) : CameraRuntimeEvent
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
        is CameraRuntimeEvent.SessionConnecting -> current.copy(
            session = CameraSessionState.Connecting(event.generation),
            catalog = CameraCatalogState.Absent,
            foregroundExecution = ForegroundExecutionState.CONNECTING,
            issueID = null,
        )
        is CameraRuntimeEvent.SessionReady -> current.copy(
            session = CameraSessionState.TransportReady(event.identity),
            catalog = CameraCatalogState.Absent,
            foregroundExecution = ForegroundExecutionState.CONNECTED_DEVICE,
            issueID = null,
        )
        is CameraRuntimeEvent.CatalogLoading -> current.copy(
            catalog = CameraCatalogState.Loading(event.identity, event.generation),
        )
        is CameraRuntimeEvent.CatalogValidated -> current.copy(
            catalog = CameraCatalogState.Validated(event.identity),
        )
        is CameraRuntimeEvent.GalleryPublished -> current.copy(
            catalog = CameraCatalogState.PublishedGallerySnapshot(event.identity),
        )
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
