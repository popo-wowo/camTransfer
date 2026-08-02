package com.camtransfer.runtime

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraRuntimeCommandReplayPolicyTest {

    @Test
    fun unseenIdempotencyKeyExecutes() {
        val decision = CameraRuntimeCommandReplayPolicy.decide(
            existing = null,
            commandType = CameraRuntimeCommandType.CONNECT,
            idempotencyKey = "connect-selected-camera",
            payloadFingerprint = "sha256:camera-a",
        )

        assertEquals(CameraRuntimeReplayDecision.Execute, decision)
    }

    @Test
    fun sameTypeKeyAndFingerprintReplaysOriginalResult() {
        val commandID = UUID.randomUUID()
        val existing = acceptedCommand(
            commandID = commandID,
            commandType = CameraRuntimeCommandType.START_MANUAL_DOWNLOAD,
            idempotencyKey = "manual-download-42",
            payloadFingerprint = "sha256:batch-a",
            resultReference = "batch-42",
        )

        val decision = CameraRuntimeCommandReplayPolicy.decide(
            existing = existing,
            commandType = CameraRuntimeCommandType.START_MANUAL_DOWNLOAD,
            idempotencyKey = "manual-download-42",
            payloadFingerprint = "sha256:batch-a",
        )

        assertEquals(
            CameraRuntimeReplayDecision.Replay(
                commandID = commandID,
                resultReference = "batch-42",
            ),
            decision,
        )
    }

    @Test
    fun sameTypeAndKeyWithDifferentFingerprintIsInvariantConflict() {
        val commandID = UUID.randomUUID()
        val existing = acceptedCommand(
            commandID = commandID,
            commandType = CameraRuntimeCommandType.START_MANUAL_DOWNLOAD,
            idempotencyKey = "manual-download-42",
            payloadFingerprint = "sha256:batch-a",
        )

        val decision = CameraRuntimeCommandReplayPolicy.decide(
            existing = existing,
            commandType = CameraRuntimeCommandType.START_MANUAL_DOWNLOAD,
            idempotencyKey = "manual-download-42",
            payloadFingerprint = "sha256:batch-b",
        )

        assertEquals(CameraRuntimeReplayDecision.FingerprintConflict(commandID), decision)
    }

    @Test
    fun sameKeyUsedForDifferentCommandTypeIsInvariantConflict() {
        val commandID = UUID.randomUUID()
        val existing = acceptedCommand(
            commandID = commandID,
            commandType = CameraRuntimeCommandType.CONNECT,
            idempotencyKey = "notification-action-9",
            payloadFingerprint = "sha256:connect",
        )

        val decision = CameraRuntimeCommandReplayPolicy.decide(
            existing = existing,
            commandType = CameraRuntimeCommandType.DISCONNECT,
            idempotencyKey = "notification-action-9",
            payloadFingerprint = "sha256:disconnect",
        )

        assertEquals(CameraRuntimeReplayDecision.FingerprintConflict(commandID), decision)
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankIdempotencyKeyIsRejectedBeforeJournalLookup() {
        CameraRuntimeCommandReplayPolicy.decide(
            existing = null,
            commandType = CameraRuntimeCommandType.CONNECT,
            idempotencyKey = " ",
            payloadFingerprint = "sha256:camera-a",
        )
    }

    private fun acceptedCommand(
        commandID: UUID,
        commandType: CameraRuntimeCommandType,
        idempotencyKey: String,
        payloadFingerprint: String,
        resultReference: String? = null,
    ): AcceptedCameraRuntimeCommand = AcceptedCameraRuntimeCommand(
        commandID = commandID,
        commandType = commandType,
        idempotencyKey = idempotencyKey,
        payloadFingerprint = payloadFingerprint,
        resultReference = resultReference,
    )
}
