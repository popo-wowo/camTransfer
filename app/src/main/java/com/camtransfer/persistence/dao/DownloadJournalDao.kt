package com.camtransfer.persistence.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadItemEntity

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

    @Query("SELECT * FROM download_item WHERE itemID = :itemID LIMIT 1")
    suspend fun findItem(itemID: String): DownloadItemEntity?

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
}
