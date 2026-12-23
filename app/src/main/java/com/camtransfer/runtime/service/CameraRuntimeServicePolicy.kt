package com.camtransfer.runtime.service

import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraPairingState
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraSessionRuntime
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.CameraExecutionState
import com.camtransfer.runtime.CameraRecoveryKind
import java.util.UUID

enum class CameraRuntimeNullIntentAction {
    PUBLISH_RECOVERY_OFFER_ONLY,
}

data class CameraRuntimeServiceDecision(
    val foregroundRequired: Boolean,
    val holdWifiLock: Boolean,
    val holdWakeLock: Boolean,
    val stopSelf: Boolean,
)

object CameraRuntimeServicePolicy {
    fun decide(
        snapshot: CameraRuntimeSnapshot,
        hasBoundClients: Boolean,
    ): CameraRuntimeServiceDecision {
        val connected = snapshot.session is CameraSessionState.TransportReady
        val cameraRecovery = (snapshot.execution as? CameraExecutionState.Recovering)?.kind ==
            CameraRecoveryKind.CAMERA_TRANSFER
        val active = snapshot.session is CameraSessionState.Connecting ||
            snapshot.session is CameraSessionState.TransportReady ||
            snapshot.session is CameraSessionState.Disconnecting ||
            snapshot.pairing != CameraPairingState.IDLE ||
            cameraRecovery
        return CameraRuntimeServiceDecision(
            foregroundRequired = active,
            holdWifiLock = connected,
            holdWakeLock = connected,
            stopSelf = !active && !hasBoundClients,
        )
    }

    fun nullIntentAction(): CameraRuntimeNullIntentAction =
        CameraRuntimeNullIntentAction.PUBLISH_RECOVERY_OFFER_ONLY
}

enum class CameraRuntimeAccessIssue {
    CAMERA_PERMISSION,
    FOREGROUND_DENIED,
    SERVICE_UNAVAILABLE,
}

object CameraRuntimeServiceStartPolicy {
    fun accessIssue(
        command: CameraRuntimeCommand,
        appForeground: Boolean,
        serviceForeground: Boolean,
        cameraPermission: Boolean,
    ): CameraRuntimeAccessIssue? = when {
        !requiresCameraForegroundService(command) -> null
        !cameraPermission -> CameraRuntimeAccessIssue.CAMERA_PERMISSION
        !appForeground && !serviceForeground -> CameraRuntimeAccessIssue.FOREGROUND_DENIED
        else -> null
    }

    fun requiresCameraForegroundService(command: CameraRuntimeCommand): Boolean =
        command == CameraRuntimeCommand.PairAndConnect ||
            command == CameraRuntimeCommand.ConfirmPairingAndConnect ||
            command is CameraRuntimeCommand.Connect ||
            command is CameraRuntimeCommand.LoadGallery ||
            command is CameraRuntimeCommand.StartManualDownload ||
            command is CameraRuntimeCommand.StartQuickDownload ||
            command is CameraRuntimeCommand.ConfirmRecovery

    fun requiresStartedService(command: CameraRuntimeCommand): Boolean =
        requiresCameraForegroundService(command)
}

object CameraRuntimeNotificationPolicy {
    fun text(snapshot: CameraRuntimeSnapshot): String = when {
        snapshot.download.ownsExclusiveMediaLane -> "正在从相机下载文件"
        snapshot.pairing == CameraPairingState.SCANNING -> "正在搜索配对相机"
        snapshot.pairing == CameraPairingState.AWAITING_CONFIRMATION -> "等待完成相机配对确认"
        snapshot.session is CameraSessionState.Connecting -> "正在连接相机"
        snapshot.session is CameraSessionState.Disconnecting -> "正在安全断开相机"
        snapshot.session is CameraSessionState.TransportReady -> "相机已连接，后台保持媒体会话"
        else -> "相机会话未连接"
    }
}

object CameraRuntimeServiceDisconnect {
    suspend fun execute(
        runtime: CameraSessionRuntime,
        source: String,
        reason: String,
    ): CameraRuntimeCommandResult {
        runtime.requestConnectionCancellation()
        val token = UUID.randomUUID()
        return runtime.send(
            CameraRuntimeCommandEnvelope(
                commandID = UUID.randomUUID(),
                idempotencyKey = "disconnect-$source:$token",
                payloadFingerprint = reason,
                command = CameraRuntimeCommand.Disconnect(reason),
            ),
        )
    }
}
