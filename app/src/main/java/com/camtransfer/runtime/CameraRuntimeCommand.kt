package com.camtransfer.runtime

import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadTransferMode
import java.util.UUID

enum class CameraRuntimeCommandType {
    PAIR_AND_CONNECT,
    CONFIRM_PAIRING_AND_CONNECT,
    CONNECT,
    DISCONNECT,
    FORGET_PAIRING,
    LOAD_GALLERY,
    START_MANUAL_DOWNLOAD,
    START_QUICK_DOWNLOAD,
    PAUSE_DOWNLOAD,
    CANCEL_DOWNLOAD,
    CONFIRM_RECOVERY,
    DISCARD_RECOVERY,
}

sealed interface CameraRuntimeCommand {
    val type: CameraRuntimeCommandType

    data object PairAndConnect : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.PAIR_AND_CONNECT
    }

    data object ConfirmPairingAndConnect : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.CONFIRM_PAIRING_AND_CONNECT
    }

    data class Connect(val cameraID: String) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.CONNECT
    }

    data class Disconnect(val reason: String) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.DISCONNECT
    }

    data class ForgetPairing(
        val cameraID: String,
        val selectionRevision: Long,
        val confirmationID: UUID = UUID.randomUUID(),
    ) : CameraRuntimeCommand {
        init {
            require(cameraID.isNotBlank() && selectionRevision >= 0)
        }

        val fingerprint: String get() = "forget-pairing:$cameraID:$selectionRevision"
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.FORGET_PAIRING
    }

    data class LoadGallery(val queryFingerprint: String) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.LOAD_GALLERY
    }

    data class StartManualDownload(
        val batchID: UUID,
        val mediaKeys: List<String>,
        val mode: DownloadTransferMode,
    ) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType =
            CameraRuntimeCommandType.START_MANUAL_DOWNLOAD
    }

    data class StartQuickDownload(
        val batchID: UUID,
        val cameraID: String,
        val rule: CameraMediaFilterRule,
        val mode: DownloadTransferMode,
        val completionPolicy: DownloadCompletionPolicy,
    ) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.START_QUICK_DOWNLOAD
    }

    data class PauseDownload(val batchID: UUID) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.PAUSE_DOWNLOAD
    }

    data class CancelDownload(val batchID: UUID) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.CANCEL_DOWNLOAD
    }

    data class ConfirmRecovery(val batchID: UUID) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.CONFIRM_RECOVERY
    }

    data class DiscardRecovery(val batchID: UUID) : CameraRuntimeCommand {
        override val type: CameraRuntimeCommandType = CameraRuntimeCommandType.DISCARD_RECOVERY
    }
}

data class CameraRuntimeCommandEnvelope(
    val commandID: UUID,
    val idempotencyKey: String,
    val payloadFingerprint: String,
    val command: CameraRuntimeCommand,
) {
    init {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(payloadFingerprint.isNotBlank()) { "payloadFingerprint must not be blank" }
    }
}
