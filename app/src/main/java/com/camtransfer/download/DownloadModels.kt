package com.camtransfer.download

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionFence
import java.util.UUID

enum class DownloadBatchOrigin {
    GALLERY_MANUAL,
    QUICK_DOWNLOAD,
    RECOVERY,
}

enum class DownloadAttemptKind {
    NORMAL,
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

data class CameraDownloadRequest(
    val locator: CameraMediaLocator,
    val identity: CameraMediaIdentity,
    val mode: DownloadTransferMode,
)

sealed interface CameraDownloadTarget {
    val persistedBatchID: UUID?

    data class CameraSessionTarget(
        val fence: CameraSessionFence,
        override val persistedBatchID: UUID? = null,
    ) : CameraDownloadTarget

    data class LocalCommitTarget(
        override val persistedBatchID: UUID,
    ) : CameraDownloadTarget
}

data class CameraDownloadSubmission(
    val submissionID: UUID,
    val rootOrigin: DownloadBatchOrigin,
    val attemptKind: DownloadAttemptKind,
    val requests: List<CameraDownloadRequest>,
    val completionPolicy: DownloadCompletionPolicy,
    val target: CameraDownloadTarget,
    val priorGalleryIdentity: CameraCatalogIdentity? = null,
    val entitlementLeaseID: String = "submission:$submissionID",
) {
    init {
        require(requests.isNotEmpty()) { "download submission must not be empty" }
        require(entitlementLeaseID.isNotBlank()) { "download entitlement lease must not be blank" }
        when (attemptKind) {
            DownloadAttemptKind.NORMAL -> {
                require(target is CameraDownloadTarget.CameraSessionTarget && target.persistedBatchID == null) {
                    "normal download requires a new camera session target"
                }
                require(requests.all { it.locator.sessionID == target.fence.sessionID }) {
                    "normal download submission contains stale media locators"
                }
                require(requests.map { it.locator }.distinct().size == requests.size) {
                    "normal download submission contains duplicate media locators"
                }
            }
            DownloadAttemptKind.RECOVERY -> {
                require(target.persistedBatchID != null) { "recovery download target requires persistedBatchID" }
                val keys = requests.map {
                    requireNotNull(DownloadRecoveryPolicy.stableMediaKey(it.identity)) {
                        "recovery download requires stable media identity"
                    }
                }
                require(keys.distinct().size == requests.size) {
                    "recovery download submission contains duplicate stable media identity"
                }
            }
        }
    }
}

data class CameraDownloadBatchIdentity(
    val persistedBatchID: UUID,
    val rootOrigin: DownloadBatchOrigin,
    val attemptKind: DownloadAttemptKind,
    val completionPolicy: DownloadCompletionPolicy,
    val priorGalleryIdentity: CameraCatalogIdentity?,
    val activeTarget: CameraDownloadTarget,
)

sealed interface DownloadSubmissionAdmission {
    data object Accepted : DownloadSubmissionAdmission
    data class RecoverableBatchExists(val persistedBatchID: UUID) : DownloadSubmissionAdmission
}

class DownloadSubmissionAdmissionException(
    val admission: DownloadSubmissionAdmission.RecoverableBatchExists,
) : IllegalStateException(
    "recoverable download batch must be reconciled or explicitly discarded: ${admission.persistedBatchID}",
)

enum class DownloadTerminalOutcome {
    COMPLETED,
    USER_CANCELLED,
    PAUSED,
    NO_MATCH,
    QUERY_FAILED,
    ADMISSION_REJECTED,
    FAILED_RECOVERABLE,
    FAILED_TERMINAL,
    SYSTEM_STOPPED,
}

sealed interface DownloadTerminalRoute {
    data object ReturnToGallery : DownloadTerminalRoute
    data object DisconnectToHome : DownloadTerminalRoute
    data object PreserveRecovery : DownloadTerminalRoute
}

object DownloadTerminalOutcomeRouter {
    @Suppress("UNUSED_PARAMETER")
    fun route(
        rootOrigin: DownloadBatchOrigin,
        completionPolicy: DownloadCompletionPolicy,
        outcome: DownloadTerminalOutcome,
        transportHealthy: Boolean,
    ): DownloadTerminalRoute {
        if (outcome in RECOVERY_OUTCOMES) return DownloadTerminalRoute.PreserveRecovery
        if (!transportHealthy) return DownloadTerminalRoute.DisconnectToHome
        if (outcome == DownloadTerminalOutcome.USER_CANCELLED) {
            return DownloadTerminalRoute.ReturnToGallery
        }
        return when (completionPolicy) {
            DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY -> DownloadTerminalRoute.ReturnToGallery
            DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION -> DownloadTerminalRoute.DisconnectToHome
        }
    }

    private val RECOVERY_OUTCOMES = setOf(
        DownloadTerminalOutcome.PAUSED,
        DownloadTerminalOutcome.FAILED_RECOVERABLE,
        DownloadTerminalOutcome.SYSTEM_STOPPED,
    )
}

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
