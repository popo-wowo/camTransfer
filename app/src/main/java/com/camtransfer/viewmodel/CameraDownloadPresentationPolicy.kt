package com.camtransfer.viewmodel

import com.camtransfer.download.CameraDownloadProgress
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.runtime.CameraSessionIdentity

internal object CameraDownloadPresentationPolicy {
    fun project(
        items: List<TransferItem>,
        progress: CameraDownloadProgress,
        currentSession: CameraSessionIdentity?,
    ): List<TransferItem> {
        if (currentSession == null || progress.session != currentSession || progress.cameraID != currentSession.cameraID) return items
        val progressByHandle = progress.items.mapNotNull { entry ->
            val media = entry.media ?: return@mapNotNull null
            if (media.locator.sessionID != currentSession.sessionID ||
                media.identity.cameraID != currentSession.cameraID || entry.record.batchID != progress.batchID
            ) return@mapNotNull null
            media.locator.objectHandle.toInt() to entry
        }.toMap()
        return items.map { item ->
            if (item.sourceSession != currentSession) return@map item
            val entry = progressByHandle[item.file.info.handle] ?: return@map item
            val state = when (entry.record.state) {
                DownloadItemJournalState.QUEUED,
                DownloadItemJournalState.RESOLVING,
                DownloadItemJournalState.PAUSED,
                DownloadItemJournalState.CANCELLED,
                -> TransferState.PENDING
                DownloadItemJournalState.TRANSFERRING -> TransferState.DOWNLOADING
                DownloadItemJournalState.COMMITTING -> TransferState.SAVING
                DownloadItemJournalState.COMPLETED -> if (entry.finalUri != null) TransferState.DONE else TransferState.SAVING
                DownloadItemJournalState.FAILED_RECOVERABLE,
                DownloadItemJournalState.FAILED_TERMINAL,
                -> TransferState.ERROR
            }
            val fraction = if (entry.record.expectedBytes > 0) {
                (entry.record.bytesTransferred.toDouble() / entry.record.expectedBytes).toFloat().coerceIn(0f, 1f)
            } else 0f
            item.copy(
                state = state,
                progress = if (state == TransferState.DONE) 1f else fraction,
                error = if (state == TransferState.ERROR) "下载未完成，请重试" else null,
            )
        }
    }
}
