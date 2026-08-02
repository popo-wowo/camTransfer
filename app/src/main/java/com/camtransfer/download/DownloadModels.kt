package com.camtransfer.download

import com.camtransfer.media.CameraMediaReference
import java.util.UUID

enum class DownloadBatchOrigin {
    GALLERY_MANUAL,
    QUICK_DOWNLOAD,
    RECOVERY,
}

enum class DownloadCompletionPolicy {
    KEEP_SESSION_AND_RETURN_GALLERY,
    DISCONNECT_AFTER_COMPLETION,
}

enum class DownloadTransferMode {
    ORIGINAL,
    COMPRESSED,
}

data class DownloadItemRequest(
    val media: CameraMediaReference,
    val mode: DownloadTransferMode,
)

data class DownloadBatchRequest(
    val batchID: UUID? = null,
    val origin: DownloadBatchOrigin,
    val completionPolicy: DownloadCompletionPolicy,
    val entitlementLeaseID: String,
    val items: List<DownloadItemRequest>,
)

sealed interface DownloadRuntimeState {
    data object Idle : DownloadRuntimeState
    data class Queued(val batchID: UUID) : DownloadRuntimeState
    data class Active(val batchID: UUID, val ordinal: Int) : DownloadRuntimeState
    data class Stopping(val batchID: UUID) : DownloadRuntimeState
    data class Paused(val batchID: UUID) : DownloadRuntimeState
    data class Completed(val batchID: UUID) : DownloadRuntimeState
    data class Cancelled(val batchID: UUID) : DownloadRuntimeState
    data class Failed(val batchID: UUID, val recoverable: Boolean) : DownloadRuntimeState
}

enum class DownloadStopDisposition {
    PAUSE,
    CANCEL,
}
