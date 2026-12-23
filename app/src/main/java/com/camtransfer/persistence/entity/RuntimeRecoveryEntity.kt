package com.camtransfer.persistence.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "runtime_recovery")
data class RuntimeRecoveryEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val lastStopCause: String,
    val lastSessionID: String?,
    val lastGeneration: Long,
    val cameraRecoveryRequired: Boolean,
    val activeBatchID: String?,
    val updatedAtEpochMillis: Long,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
