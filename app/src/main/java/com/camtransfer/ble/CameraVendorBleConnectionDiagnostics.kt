package com.camtransfer.ble

import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact
import java.util.UUID

internal object CameraVendorBleConnectionDiagnostics {
    fun apStateLabel(state: ByteArray?): String = when {
        state == null -> "MISSING"
        state.size < 2 -> "MALFORMED"
        CameraVendorBleTransferActivationPolicy.isReadyToJoinWifi(state) -> "READY"
        CameraVendorBleTransferActivationPolicy.isApLaunchInProgress(state) -> "LAUNCHING"
        else -> "OTHER_NOT_READY"
    }

    fun correlation(sessionID: UUID, generation: Long): String =
        "connectionSessionID=$sessionID connectionGeneration=$generation"

    fun rememberedAttempt(
        sessionID: UUID,
        generation: Long,
        authorization: CameraPairingAuthorizationFact?,
        reuseHandshake: Boolean,
    ): String {
        val source = when (authorization) {
            CameraPairingAuthorizationFact.SATISFIED -> "remembered_record"
            CameraPairingAuthorizationFact.REQUIRED -> "explicit_required_fact"
            null -> "missing_fact"
        }
        return "Remembered BLE attempt ${correlation(sessionID, generation)} " +
            "pairingAuthorizationFact=${authorization ?: "UNKNOWN"} pairingAuthorizationSource=$source " +
            "handshakeMode=${CameraVendorBleHandshakeMode.forRememberedGallery(authorization)} " +
            "reuseHandshake=$reuseHandshake"
    }
}
