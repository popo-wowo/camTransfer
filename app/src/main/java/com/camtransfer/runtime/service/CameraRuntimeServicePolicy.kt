package com.camtransfer.runtime.service

import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraSessionState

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
        val active = snapshot.session !is CameraSessionState.Idle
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
