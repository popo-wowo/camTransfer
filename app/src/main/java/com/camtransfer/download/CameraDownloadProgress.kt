package com.camtransfer.download

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID

data class CameraDownloadItemProgress(
    val record: DownloadItemJournalRecord,
    val media: CameraMediaReference?,
    val finalUri: String? = null,
)

data class CameraDownloadProgress(
    val batchID: UUID,
    val cameraID: String,
    val session: CameraSessionIdentity?,
    val items: List<CameraDownloadItemProgress>,
)
