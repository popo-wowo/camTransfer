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
    val rootOrigin: String,
    val attemptKind: String = "NORMAL",
    val completionPolicy: String,
    val entitlementLeaseID: String,
    val state: DownloadBatchJournalState,
    val stateVersion: Long,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    val origin: String get() = rootOrigin
}

data class DownloadItemJournalRecord(
    val itemID: UUID,
    val batchID: UUID,
    val ordinal: Int,
    val batchMediaKey: String,
    val stableMediaKey: String?,
    val identityStrength: String,
    val transferMode: String = "ORIGINAL",
    val state: DownloadItemJournalState,
    val stateVersion: Long,
    val bytesTransferred: Long,
    val expectedBytes: Long,
    val updatedAtEpochMillis: Long,
)

enum class DownloadCommitJournalPhase {
    INTENT_PERSISTED,
    STAGING_ALLOCATED,
    TRANSFER_VERIFIED,
    COMMIT_STARTED,
    PROVIDER_URI_PERSISTED,
    COMMIT_PUBLISHED,
    READBACK_VERIFIED,
    COMPLETED,
}

data class DownloadCommitJournalRecord(
    val itemID: UUID,
    val externalAllocationKey: String,
    val sinkType: String,
    val targetDescriptor: String,
    val appStagingPath: String?,
    val providerUri: String?,
    val finalUri: String?,
    val commitStage: DownloadCommitJournalPhase,
    val phaseVersion: Long,
    val verifiedSize: Long?,
    val verifiedHash: String?,
    val errorClass: String? = null,
    val errorMessage: String? = null,
    val providerUpdateCount: Int? = null,
    val expectedBytes: Long? = null,
    val actualBytes: Long? = null,
)

data class RuntimeRecoveryJournalRecord(
    val lastStopCause: String,
    val lastSessionID: UUID?,
    val lastGeneration: Long,
    val cameraRecoveryRequired: Boolean,
    val activeBatchID: UUID?,
    val updatedAtEpochMillis: Long,
)

data class DownloadedMediaJournalRecord(
    val cameraID: String,
    val mediaKey: String,
    val uri: String,
    val downloadedAtEpochMillis: Long,
    val eligibleForCrossSessionHistory: Boolean,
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

    suspend fun compareAndSetDownloadBatchState(
        batchID: UUID,
        expectedStateVersion: Long,
        newState: DownloadBatchJournalState,
        updatedAtEpochMillis: Long,
    ): Boolean

    suspend fun beginDownloadBatchRecoveryAttempt(
        batchID: UUID,
        expectedStateVersion: Long,
        updatedAtEpochMillis: Long,
    ): Boolean

    suspend fun downloadBatch(batchID: UUID): DownloadBatchJournalRecord?

    suspend fun compareAndSetDownloadItemState(
        itemID: UUID,
        expectedStateVersion: Long,
        newState: DownloadItemJournalState,
        bytesTransferred: Long,
        updatedAtEpochMillis: Long,
    ): Boolean

    suspend fun downloadItem(itemID: UUID): DownloadItemJournalRecord?

    suspend fun downloadItems(batchID: UUID): List<DownloadItemJournalRecord>

    suspend fun persistDownloadCommit(commit: DownloadCommitJournalRecord)

    suspend fun compareAndSetDownloadCommitPhase(
        itemID: UUID,
        expectedPhaseVersion: Long,
        newPhase: DownloadCommitJournalPhase,
        appStagingPath: String?,
        providerUri: String?,
        finalUri: String?,
        verifiedSize: Long?,
        verifiedHash: String?,
    ): Boolean

    suspend fun recordDownloadCommitEvidence(
        itemID: UUID,
        errorClass: String?,
        errorMessage: String?,
        providerUpdateCount: Int?,
        expectedBytes: Long?,
        actualBytes: Long?,
    )

    suspend fun downloadCommit(itemID: UUID): DownloadCommitJournalRecord?

    suspend fun deleteDownloadCommit(itemID: UUID): Boolean

    suspend fun findRecoverableBatch(): DownloadBatchJournalRecord?

    suspend fun discardRecoverableBatch(batchID: UUID): Boolean

    suspend fun recordDownloadedMedia(media: DownloadedMediaJournalRecord)

    suspend fun downloadedMedia(
        cameraID: String,
        mediaKey: String,
    ): DownloadedMediaJournalRecord?

    suspend fun persistRuntimeRecovery(record: RuntimeRecoveryJournalRecord)

    suspend fun runtimeRecovery(): RuntimeRecoveryJournalRecord?
}
