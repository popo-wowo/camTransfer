package com.camtransfer.gallery

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CameraGalleryMode {
    THUMBNAILS,
    HIGH_DEFINITION_PREVIEW,
}

class CameraGallerySession(
    val snapshot: CameraGallerySnapshot,
    private val gateway: GalleryMediaGateway,
    private val isCurrentCatalog: (CameraCatalogIdentity) -> Boolean,
    private val requestDisconnect: suspend (reason: String) -> Unit,
) {
    @Volatile
    private var mode = CameraGalleryMode.THUMBNAILS
    private val mediaHandles = snapshot.media.mapTo(mutableSetOf()) { it.locator.objectHandle }

    private val _thumbnails = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())
    val thumbnails: StateFlow<Map<Long, ByteArray>> = _thumbnails.asStateFlow()

    private val _highDefinitionPreviews = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())
    val highDefinitionPreviews: StateFlow<Map<Long, ByteArray>> = _highDefinitionPreviews.asStateFlow()

    init {
        require(snapshot.identity.sessionID == gateway.identity.sessionID) {
            "Gallery gateway belongs to a different session"
        }
        require(snapshot.identity.cameraID == gateway.identity.cameraID) {
            "Gallery gateway belongs to a different camera"
        }
    }

    fun setMode(next: CameraGalleryMode) {
        mode = next
    }

    suspend fun loadThumbnail(media: CameraMediaReference): Boolean {
        if (mode != CameraGalleryMode.THUMBNAILS) return false
        validateMedia(media)
        if (!isCurrentCatalog(snapshot.identity)) return false
        val bytes = gateway.readThumbnail(media)
        if (mode != CameraGalleryMode.THUMBNAILS || !isCurrentCatalog(snapshot.identity)) return false
        _thumbnails.value = _thumbnails.value + (media.locator.objectHandle to bytes)
        return true
    }

    suspend fun loadHighDefinitionPreview(media: CameraMediaReference): Boolean {
        if (mode != CameraGalleryMode.HIGH_DEFINITION_PREVIEW) return false
        validateMedia(media)
        if (!isCurrentCatalog(snapshot.identity)) return false
        val bytes = gateway.readPreview(media)
        if (mode != CameraGalleryMode.HIGH_DEFINITION_PREVIEW || !isCurrentCatalog(snapshot.identity)) return false
        _highDefinitionPreviews.value =
            _highDefinitionPreviews.value + (media.locator.objectHandle to bytes)
        return true
    }

    suspend fun loadExplicitPreview(media: CameraMediaReference): ByteArray {
        validateMedia(media)
        check(isCurrentCatalog(snapshot.identity)) { "Gallery snapshot is stale" }
        val bytes = gateway.readPreview(media)
        check(isCurrentCatalog(snapshot.identity)) { "Gallery snapshot became stale" }
        _highDefinitionPreviews.value =
            _highDefinitionPreviews.value + (media.locator.objectHandle to bytes)
        return bytes
    }

    suspend fun exit(reason: String) {
        requestDisconnect(reason)
    }

    private fun validateMedia(media: CameraMediaReference) {
        require(media.locator.objectHandle in mediaHandles) { "media is not part of the published Gallery snapshot" }
        require(media.locator.sessionID == snapshot.identity.sessionID) { "media belongs to a stale session" }
        require(media.identity.cameraID == snapshot.identity.cameraID) { "media belongs to another camera" }
    }
}
