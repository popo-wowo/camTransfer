package com.camtransfer.persistence

import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import java.util.UUID

sealed interface RuntimeCommandAdmission {
    data class Accepted(val commandID: UUID) : RuntimeCommandAdmission
    data class Replay(
        val commandID: UUID,
        val resultReference: String?,
    ) : RuntimeCommandAdmission

    data class FingerprintConflict(
        val existingCommandID: UUID,
    ) : RuntimeCommandAdmission
}

enum class DownloadBatchJournalState {
    QUEUED,
    ACTIVE,
    STOPPING,
    PAUSED,
    RECOVERING,
    FAILED_RECOVERABLE,
    COMPLETED,
    FAILED_TERMINAL,
    CANCELLED,
}

enum class DownloadItemJournalState {
    QUEUED,
    RESOLVING,
    TRANSFERRING,
    COMMITTING,
    COMPLETED,
    PAUSED,
    FAILED_RECOVERABLE,
    FAILED_TERMINAL,
    CANCELLED,
}

data class DownloadBatchJournalRecord(
    val batchID: UUID,
    val cameraID: String,
    val origin: String,
    val completionPolicy: String,
    val entitlementLeaseID: String,
    val state: DownloadBatchJournalState,
    val stateVersion: Long,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)

data class DownloadItemJournalRecord(
    val itemID: UUID,
    val batchID: UUID,
    val ordinal: Int,
    val batchMediaKey: String,
    val stableMediaKey: String?,
    val identityStrength: String,
    val state: DownloadItemJournalState,
    val stateVersion: Long,
    val bytesTransferred: Long,
    val expectedBytes: Long,
    val updatedAtEpochMillis: Long,
)

interface RuntimeJournal {
    suspend fun acceptCommand(
        envelope: CameraRuntimeCommandEnvelope,
        acceptedAtEpochMillis: Long,
    ): RuntimeCommandAdmission

    suspend fun completeCommand(
        commandID: UUID,
        resultReference: String?,
        completedAtEpochMillis: Long,
    )

    suspend fun createDownloadBatch(
        batch: DownloadBatchJournalRecord,
        items: List<DownloadItemJournalRecord>,
    )

    suspend fun compareAndSetDownloadItemState(
        itemID: UUID,
        expectedStateVersion: Long,
        newState: DownloadItemJournalState,
        bytesTransferred: Long,
        updatedAtEpochMillis: Long,
    ): Boolean

    suspend fun downloadItem(itemID: UUID): DownloadItemJournalRecord?

    suspend fun findRecoverableBatch(): DownloadBatchJournalRecord?
}
