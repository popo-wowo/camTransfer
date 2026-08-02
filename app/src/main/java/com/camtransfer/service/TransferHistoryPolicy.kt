package com.camtransfer.service

import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState

object TransferHistoryPolicy {
    fun downloadCenterItems(
        historyItems: List<TransferItem>,
        queueItems: List<TransferItem>,
    ): List<TransferItem> = (queueItems + historyItems)
        .distinctBy { it.file.info.handle }

    fun syncQueueWithGalleryFiles(
        currentItems: List<TransferItem>,
        currentFilesByHandle: Map<Int, CameraFile>,
        isDownloaded: (CameraFile) -> Boolean,
    ): List<TransferItem> = currentItems.map { item ->
        val currentFile = currentFilesByHandle[item.file.info.handle]
        when {
            currentFile == null -> item
            isDownloaded(currentFile) -> item.copy(
                file = currentFile,
                state = TransferState.DONE,
                progress = 1f,
                error = null,
            )
            item.state == TransferState.DONE -> item
            else -> item.copy(file = currentFile)
        }
    }
}
