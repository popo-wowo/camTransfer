package com.camtransfer.persistence.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "download_item",
    foreignKeys = [
        ForeignKey(
            entity = DownloadBatchEntity::class,
            parentColumns = ["batchID"],
            childColumns = ["batchID"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["batchID"]),
        Index(value = ["batchID", "ordinal"], unique = true),
        Index(value = ["batchID", "batchMediaKey"], unique = true),
    ],
)
data class DownloadItemEntity(
    @PrimaryKey val itemID: String,
    val batchID: String,
    val ordinal: Int,
    val batchMediaKey: String,
    val stableMediaKey: String?,
    val identityStrength: String,
    val transferMode: String,
    val state: String,
    val stateVersion: Long,
    val bytesTransferred: Long,
    val expectedBytes: Long,
    val updatedAtEpochMillis: Long,
)
