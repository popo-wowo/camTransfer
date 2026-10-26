package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraDecodeFailureKind
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.runtime.CameraCatalogIdentity

enum class CameraGalleryHDPreviewMode {
    LIST,
    FULLSCREEN,
}

data class CameraGalleryHDPreviewFocus(
    val mode: CameraGalleryHDPreviewMode,
    val current: CameraMediaReference,
    val next: CameraMediaReference? = null,
    val previous: CameraMediaReference? = null,
    val visible: List<CameraMediaReference> = emptyList(),
) {
    fun priority(): List<CameraMediaReference> = when (mode) {
        CameraGalleryHDPreviewMode.LIST -> listOf(current) + visible
        CameraGalleryHDPreviewMode.FULLSCREEN -> listOfNotNull(current, next, previous)
    }.distinctBy { it.locator.objectHandle }
}

object CameraGalleryHDPreviewFocusPolicy {
    fun fullscreen(
        catalog: List<CameraMediaReference>,
        currentHandle: Long,
        displayedHandles: List<Long>? = null,
    ): CameraGalleryHDPreviewFocus? {
        val displayed = if (displayedHandles == null) catalog else {
            if (displayedHandles.size > 3 || displayedHandles.distinct().size != displayedHandles.size) return null
            val byHandle = catalog.associateBy { it.locator.objectHandle }
            displayedHandles.map { byHandle[it] ?: return null }
        }
        val index = displayed.indexOfFirst { it.locator.objectHandle == currentHandle }
        if (index < 0) return null
        return CameraGalleryHDPreviewFocus(
            mode = CameraGalleryHDPreviewMode.FULLSCREEN,
            current = displayed[index],
            next = displayed.getOrNull(index + 1),
            previous = displayed.getOrNull(index - 1),
        )
    }

    fun list(
        catalog: List<CameraMediaReference>,
        currentHandle: Long,
        visibleHandles: List<Long> = emptyList(),
    ): CameraGalleryHDPreviewFocus? = catalog.firstOrNull {
        it.locator.objectHandle == currentHandle
    }?.let { current ->
        val byHandle = catalog.associateBy { it.locator.objectHandle }
        val visible = visibleHandles.distinct().map { byHandle[it] ?: return null }
        CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, current, visible = visible)
    }
}

sealed interface CameraGalleryHDPreviewLoadState {
    data object Loading : CameraGalleryHDPreviewLoadState
    data class Loaded(
        val bytes: ByteArray,
        val decoded: CameraDecodedImage,
        val displayMetadata: CameraMediaDisplayMetadata,
    ) : CameraGalleryHDPreviewLoadState
    data class Failed(
        val message: String,
        val terminal: Boolean = false,
        val decodeFailureKind: CameraDecodeFailureKind? = null,
    ) : CameraGalleryHDPreviewLoadState
}

data class CameraGalleryHDPreviewSnapshot(
    val catalogIdentity: CameraCatalogIdentity,
    val focus: CameraGalleryHDPreviewFocus? = null,
    val entries: Map<Long, CameraGalleryHDPreviewLoadState> = emptyMap(),
    val suspended: Boolean = false,
    val terminal: Boolean = false,
    val terminalFailure: CameraGalleryHDPreviewTerminalFailure? = null,
)

enum class CameraGalleryHDPreviewFailureDisposition {
    ITEM,
    TERMINAL,
}

data class CameraGalleryHDPreviewTerminalFailure(
    val catalogIdentity: CameraCatalogIdentity,
    val objectHandle: Long,
    val message: String,
    val cause: Throwable,
)
