package com.camtransfer.persistence.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.camtransfer.persistence.entity.RuntimeCommandEntity

@Dao
interface RuntimeCommandDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(command: RuntimeCommandEntity): Long

    @Query(
        """
        SELECT * FROM runtime_command
        WHERE commandType = :commandType AND idempotencyKey = :idempotencyKey
        LIMIT 1
        """,
    )
    suspend fun find(
        commandType: String,
        idempotencyKey: String,
    ): RuntimeCommandEntity?

    @Query("SELECT * FROM runtime_command WHERE commandID = :commandID LIMIT 1")
    suspend fun findByID(commandID: String): RuntimeCommandEntity?

    @Query(
        """
        UPDATE runtime_command
        SET state = 'COMPLETED',
            resultReference = :resultReference,
            completedAtEpochMillis = :completedAtEpochMillis
        WHERE commandID = :commandID AND state = 'ACCEPTED'
        """,
    )
    suspend fun complete(
        commandID: String,
        resultReference: String?,
        completedAtEpochMillis: Long,
    ): Int
}
