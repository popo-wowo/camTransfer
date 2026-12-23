package com.camtransfer.persistence.entity

import androidx.room.Entity

@Entity(
    tableName = "downloaded_media",
    primaryKeys = ["cameraID", "mediaKey"],
)
data class DownloadedMediaEntity(
    val cameraID: String,
    val mediaKey: String,
    val uri: String,
    val downloadedAtEpochMillis: Long,
    val eligibleForCrossSessionHistory: Boolean,
)
