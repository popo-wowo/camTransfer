package com.camtransfer.persistence.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadCommitEntity
import com.camtransfer.persistence.entity.DownloadItemEntity
import com.camtransfer.persistence.entity.DownloadedMediaEntity

@Dao
interface DownloadJournalDao {
    @Insert
    suspend fun insertBatch(batch: DownloadBatchEntity)

    @Insert
    suspend fun insertItems(items: List<DownloadItemEntity>)

    @Query("SELECT COUNT(*) FROM download_batch WHERE state IN (:states)")
    suspend fun countBatchesInStates(states: List<String>): Int

    @Query(
        """
        SELECT * FROM download_batch
        WHERE state IN (:states)
        ORDER BY createdAtEpochMillis ASC
        LIMIT 1
        """,
    )
    suspend fun findFirstBatchInStates(states: List<String>): DownloadBatchEntity?

    @Query("SELECT * FROM download_batch WHERE batchID = :batchID LIMIT 1")
    suspend fun findBatch(batchID: String): DownloadBatchEntity?

    @Query(
        """
        UPDATE download_batch
        SET state = :newState,
            stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :updatedAtEpochMillis
        WHERE batchID = :batchID AND stateVersion = :expectedStateVersion
        """,
    )
    suspend fun compareAndSetBatchState(
        batchID: String,
        expectedStateVersion: Long,
        newState: String,
        updatedAtEpochMillis: Long,
    ): Int

    @Query(
        """
        UPDATE download_batch
        SET attemptKind = 'RECOVERY',
            state = 'RECOVERING',
            stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :updatedAtEpochMillis
        WHERE batchID = :batchID AND stateVersion = :expectedStateVersion
        """,
    )
    suspend fun beginRecoveryAttempt(
        batchID: String,
        expectedStateVersion: Long,
        updatedAtEpochMillis: Long,
    ): Int

    @Query("SELECT * FROM download_item WHERE itemID = :itemID LIMIT 1")
    suspend fun findItem(itemID: String): DownloadItemEntity?

    @Query("SELECT * FROM download_item WHERE batchID = :batchID ORDER BY ordinal ASC")
    suspend fun findItems(batchID: String): List<DownloadItemEntity>

    @Query(
        """
        UPDATE download_item
        SET state = :newState,
            stateVersion = stateVersion + 1,
            bytesTransferred = :bytesTransferred,
            updatedAtEpochMillis = :updatedAtEpochMillis
        WHERE itemID = :itemID AND stateVersion = :expectedStateVersion
        """,
    )
    suspend fun compareAndSetItemState(
        itemID: String,
        expectedStateVersion: Long,
        newState: String,
        bytesTransferred: Long,
        updatedAtEpochMillis: Long,
    ): Int

    @Insert
    suspend fun insertCommit(commit: DownloadCommitEntity)

    @Query("SELECT * FROM download_commit WHERE itemID = :itemID LIMIT 1")
    suspend fun findCommit(itemID: String): DownloadCommitEntity?

    @Query("DELETE FROM download_commit WHERE itemID = :itemID")
    suspend fun deleteCommit(itemID: String): Int

    @Query(
        """
        UPDATE download_commit
        SET commitPhase = :newPhase,
            phaseVersion = phaseVersion + 1,
            stagingUriOrPath = :stagingUriOrPath,
            finalUri = :finalUri,
            verifiedSize = :verifiedSize,
            verifiedHash = :verifiedHash,
            providerUri = :providerUri
        WHERE itemID = :itemID AND phaseVersion = :expectedPhaseVersion
        """,
    )
    suspend fun compareAndSetCommitPhase(
        itemID: String,
        expectedPhaseVersion: Long,
        newPhase: String,
        stagingUriOrPath: String?,
        providerUri: String?,
        finalUri: String?,
        verifiedSize: Long?,
        verifiedHash: String?,
    ): Int

    @Query(
        """
        UPDATE download_commit
        SET errorClass = :errorClass,
            errorMessage = :errorMessage,
            providerUpdateCount = :providerUpdateCount,
            expectedBytes = :expectedBytes,
            actualBytes = :actualBytes
        WHERE itemID = :itemID
        """,
    )
    suspend fun updateCommitEvidence(
        itemID: String,
        errorClass: String?,
        errorMessage: String?,
        providerUpdateCount: Int?,
        expectedBytes: Long?,
        actualBytes: Long?,
    ): Int

    @Query("DELETE FROM download_batch WHERE batchID = :batchID AND state IN (:states)")
    suspend fun deleteBatchInStates(batchID: String, states: List<String>): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloadedMedia(media: DownloadedMediaEntity)

    @Query(
        """
        SELECT * FROM downloaded_media
        WHERE cameraID = :cameraID AND mediaKey = :mediaKey
        LIMIT 1
        """,
    )
    suspend fun findDownloadedMedia(
        cameraID: String,
        mediaKey: String,
    ): DownloadedMediaEntity?
}
