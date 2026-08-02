package com.camtransfer.service

import com.camtransfer.model.CameraFile
import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState
import kotlinx.coroutines.CancellationException

internal object TransferDownloadFilePolicy {
    private const val STREAM_DOWNLOAD_THRESHOLD_BYTES = 64 * 1024 * 1024

    fun fileForSaveAndDownload(queuedFile: CameraFile, resolvedFile: CameraFile?): CameraFile =
        resolvedFile?.copy(thumbnail = queuedFile.thumbnail ?: resolvedFile.thumbnail) ?: queuedFile

    fun shouldStreamDownload(file: CameraFile): Boolean =
        file.info.isVideo || file.info.compressedSize >= STREAM_DOWNLOAD_THRESHOLD_BYTES
}

internal object TransferQueueDownloadModePolicy {
    fun applyPendingMode(items: List<TransferItem>, selectedMode: TransferDownloadMode): List<TransferItem> =
        items.map { item ->
            if (item.state == TransferState.PENDING) item.copy(downloadMode = effectiveMode(item.file, selectedMode))
            else item
        }

    private fun effectiveMode(file: CameraFile, selectedMode: TransferDownloadMode): TransferDownloadMode =
        if (isRawDownloadCandidate(file)) TransferDownloadMode.ORIGINAL else selectedMode

    private fun isRawDownloadCandidate(file: CameraFile): Boolean = file.info.isRaw ||
        (
            CameraFileFormatHint.RAW in file.formatHints &&
                CameraFileFormatHint.EXTENDED_STILL_CANDIDATE !in file.formatHints &&
                CameraFileFormatHint.JPG !in file.formatHints &&
                CameraFileFormatHint.HEIF !in file.formatHints &&
                CameraFileFormatHint.VIDEO !in file.formatHints
            )

    fun removePendingItems(items: List<TransferItem>, handles: Set<Int>): List<TransferItem> =
        items.filterNot { it.state == TransferState.PENDING && it.file.info.handle in handles }
}

internal object TransferPausePolicy {
    const val PAUSED_MESSAGE = "下载已暂停，可返回相册后重新选择下载"

    fun markActiveAndPendingPaused(items: List<TransferItem>): List<TransferItem> = items.map { item ->
        when (item.state) {
            TransferState.PENDING, TransferState.DOWNLOADING, TransferState.SAVING -> item.copy(
                state = TransferState.ERROR,
                progress = 0f,
                error = PAUSED_MESSAGE,
            )
            TransferState.DONE, TransferState.ERROR -> item
        }
    }
}

internal object TransferCancellationPolicy {
    fun shouldPropagate(error: Throwable): Boolean = error is CancellationException
}

internal object TransferFailurePolicy {
    const val CONNECTION_LOST_QUEUE_STOP_MESSAGE = "相机连接已断开，请重新进入相册后重试"

    fun shouldStopQueueAfterFailure(error: Throwable): Boolean {
        val causes = generateSequence(error) { it.cause }.toList()
        val messages = causes.mapNotNull { it.message }
        return causes.any { it is java.net.SocketException } || messages.any { message ->
            message.contains("Not connected to camera", true) ||
                message.contains("Socket is closed", true) ||
                message.contains("Broken pipe", true) ||
                message.contains("Connection reset", true)
        }
    }

    fun markPendingAfterFatalFailure(items: List<TransferItem>, error: String): List<TransferItem> =
        items.map { item ->
            if (item.state == TransferState.PENDING) item.copy(state = TransferState.ERROR, progress = 0f, error = error)
            else item
        }
}
