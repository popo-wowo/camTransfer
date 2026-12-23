package com.camtransfer.persistence.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "download_commit",
    foreignKeys = [
        ForeignKey(
            entity = DownloadItemEntity::class,
            parentColumns = ["itemID"],
            childColumns = ["itemID"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["externalAllocationKey"], unique = true)],
)
data class DownloadCommitEntity(
    @PrimaryKey val itemID: String,
    val externalAllocationKey: String,
    val sinkType: String,
    val targetDescriptor: String,
    val stagingUriOrPath: String?,
    val finalUri: String?,
    val commitPhase: String,
    val phaseVersion: Long,
    val verifiedSize: Long?,
    val verifiedHash: String?,
    val providerUri: String?,
    val errorClass: String?,
    val errorMessage: String?,
    val providerUpdateCount: Int?,
    val expectedBytes: Long?,
    val actualBytes: Long?,
)
