package com.camtransfer.service

import android.content.Context
import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferDownloadMode

interface CameraFileSource {
    val context: Context
    val displayName: String? get() = null

    suspend fun fastInitialFiles(): List<CameraFile> = emptyList()

    suspend fun getThumbnail(handle: Int): ByteArray

    suspend fun getThumbnailWithInfo(handle: Int): CameraThumbnail =
        CameraThumbnail(data = getThumbnail(handle))

    suspend fun resolveFile(handle: Int): CameraFile? = null

    suspend fun getPreviewImage(handle: Int): ByteArray = getFile(handle)

    suspend fun getFile(
        handle: Int,
        downloadMode: TransferDownloadMode = TransferDownloadMode.ORIGINAL,
    ): ByteArray

    suspend fun disconnect()
}

data class CameraThumbnail(
    val data: ByteArray,
    val file: CameraFile? = null,
)
