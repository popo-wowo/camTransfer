package com.camtransfer.persistence.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "download_batch",
    indices = [Index(value = ["state", "createdAtEpochMillis"])],
)
data class DownloadBatchEntity(
    @PrimaryKey val batchID: String,
    val cameraID: String,
    val origin: String,
    val attemptKind: String = "NORMAL",
    val completionPolicy: String,
    val entitlementLeaseID: String,
    val state: String,
    val stateVersion: Long,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)
