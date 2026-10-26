package com.camtransfer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
internal fun rememberGalleryThumbnailViewport(
    orderedHandles: List<Int>,
    visibleHandles: List<Int>,
    columnCount: Int,
): List<Int> = remember(orderedHandles, visibleHandles, columnCount) {
    GalleryThumbnailRequestWindowPolicy.handlesToRequest(orderedHandles, visibleHandles, columnCount)
}
