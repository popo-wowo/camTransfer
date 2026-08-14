package com.camtransfer.persistence.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.camtransfer.persistence.entity.RuntimeRecoveryEntity

@Dao
interface RuntimeRecoveryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: RuntimeRecoveryEntity)

    @Query("SELECT * FROM runtime_recovery WHERE id = 1 LIMIT 1")
    suspend fun find(): RuntimeRecoveryEntity?
}
