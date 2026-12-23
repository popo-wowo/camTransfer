package com.camtransfer.runtime

import java.util.UUID

data class AcceptedCameraRuntimeCommand(
    val commandID: UUID,
    val commandType: CameraRuntimeCommandType,
    val idempotencyKey: String,
    val payloadFingerprint: String,
    val resultReference: String? = null,
)

sealed interface CameraRuntimeReplayDecision {
    data object Execute : CameraRuntimeReplayDecision
    data class Replay(
        val commandID: UUID,
        val resultReference: String?,
    ) : CameraRuntimeReplayDecision

    data class FingerprintConflict(
        val existingCommandID: UUID,
    ) : CameraRuntimeReplayDecision
}

object CameraRuntimeCommandReplayPolicy {
    fun decide(
        existing: AcceptedCameraRuntimeCommand?,
        commandType: CameraRuntimeCommandType,
        idempotencyKey: String,
        payloadFingerprint: String,
    ): CameraRuntimeReplayDecision {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(payloadFingerprint.isNotBlank()) { "payloadFingerprint must not be blank" }
        if (existing == null) return CameraRuntimeReplayDecision.Execute

        if (
            existing.commandType != commandType ||
            existing.idempotencyKey != idempotencyKey ||
            existing.payloadFingerprint != payloadFingerprint
        ) {
            return CameraRuntimeReplayDecision.FingerprintConflict(existing.commandID)
        }

        return CameraRuntimeReplayDecision.Replay(
            commandID = existing.commandID,
            resultReference = existing.resultReference,
        )
    }
}
