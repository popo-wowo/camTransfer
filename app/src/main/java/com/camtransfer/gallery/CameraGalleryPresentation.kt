package com.camtransfer.gallery

import com.camtransfer.catalog.CameraGallerySnapshot

interface CameraGalleryIntentGateway {
    suspend fun submitViewport(handles: List<Long>, revision: Long): Boolean
    suspend fun activateHd(currentHandle: Long, mode: CameraGalleryHDPreviewMode): Boolean
    suspend fun exitHd(): Boolean
}

data class CameraGalleryPresentation(
    val catalog: CameraGallerySnapshot?,
    val thumbnails: CameraGalleryThumbnailPipelineState,
    val hd: CameraGalleryHDPreviewSnapshot?,
    val mode: CameraGalleryMode,
) {
    companion object {
        fun empty(): CameraGalleryPresentation = CameraGalleryPresentation(
            catalog = null,
            thumbnails = CameraGalleryThumbnailPipelineState(),
            hd = null,
            mode = CameraGalleryMode.THUMBNAILS,
        )
    }
}
