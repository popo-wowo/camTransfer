package com.camtransfer.gallery

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaFailureDisposition
import com.camtransfer.media.CameraMediaTransportFailurePolicy
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CameraGalleryMode {
    THUMBNAILS,
    HIGH_DEFINITION_PREVIEW,
}

internal class CameraGallerySession(
    snapshot: CameraGallerySnapshot,
    gateway: GalleryMediaGateway,
    private val isCurrentCatalog: (CameraCatalogIdentity) -> Boolean,
    private val requestDisconnect: suspend (reason: String) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    decodeRuntime: CameraGalleryDecodeRuntime? = null,
) {
    @Volatile
    private var gateway: GalleryMediaGateway = gateway
    private val _currentSnapshot = MutableStateFlow(snapshot)
    val currentSnapshot: StateFlow<CameraGallerySnapshot> = _currentSnapshot.asStateFlow()
    val snapshot: CameraGallerySnapshot get() = _currentSnapshot.value
    private val ownedDecodeRuntime = decodeRuntime ?: CameraGalleryDecodeRuntime.platform(
        scope = scope,
        isCurrentCatalog = { isCurrentCatalog(this.snapshot.identity) },
    )
    @Volatile
    private var mode = CameraGalleryMode.THUMBNAILS
    val currentMode: CameraGalleryMode get() = mode

    private val _thumbnails = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())
    val thumbnails: StateFlow<Map<Long, ByteArray>> = _thumbnails.asStateFlow()

    private val _highDefinitionPreviews = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())
    val highDefinitionPreviews: StateFlow<Map<Long, ByteArray>> = _highDefinitionPreviews.asStateFlow()

    private var latestThumbnailViewport: List<CameraMediaReference> = emptyList()
    private val thumbnailPipeline = CameraGalleryThumbnailPipeline(
        gateway = object : GalleryMediaGateway {
            override val identity get() = this@CameraGallerySession.gateway.identity
            override suspend fun readObjectInfo(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readObjectInfo(media)
            override suspend fun readThumbnail(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readThumbnail(media)
            override suspend fun readPreview(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readPreview(media)
        },
        scope = scope,
        isFenceCurrent = { fence -> isCurrentCatalog(fence.catalog) },
        classifyFailure = { error ->
            if (CameraMediaTransportFailurePolicy.isFatal(error)) CameraMediaFailureDisposition.TERMINAL
            else CameraMediaFailureDisposition.RETRYABLE
        },
        onTerminalFailure = { requestDisconnect("gallery-thumbnail-transport-lost") },
        decodeRuntime = ownedDecodeRuntime,
    )
    private val hdPreviewPipeline = CameraGalleryHDPreviewPipeline(
        catalogIdentity = snapshot.identity,
        loader = { media -> this.gateway.readPreview(media) },
        isCurrentCatalog = { isCurrentCatalog(this.snapshot.identity) },
        classifyFailure = { error ->
            if (CameraMediaTransportFailurePolicy.isFatal(error)) CameraGalleryHDPreviewFailureDisposition.TERMINAL
            else CameraGalleryHDPreviewFailureDisposition.ITEM
        },
        onTerminalFailure = {
            scope.launch { requestDisconnect("gallery-hd-transport-lost") }
        },
        scope = scope,
        decodeRuntime = ownedDecodeRuntime,
    )

    val thumbnailPipelineState = thumbnailPipeline.state
    val hdPreviewPipelineState = hdPreviewPipeline.state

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

    fun replaceGateway(next: GalleryMediaGateway) {
        require(next.identity.sessionID == snapshot.identity.sessionID) {
            "replacement Gallery gateway belongs to a stale session"
        }
        gateway = next
    }

    suspend fun submitThumbnailViewport(media: List<CameraMediaReference>) {
        mode = CameraGalleryMode.THUMBNAILS
        latestThumbnailViewport = media
        thumbnailPipeline.submitViewport(
            CameraGalleryThumbnailFence(gateway.identity, snapshot.identity),
            media,
        )
    }

    suspend fun activateHighDefinitionFocus(focus: CameraGalleryHDPreviewFocus) {
        mode = CameraGalleryMode.HIGH_DEFINITION_PREVIEW
        hdPreviewPipeline.activate(focus)
    }

    suspend fun suspendMediaPipelines() {
        suspendAndJoinAll()
    }

    suspend fun suspendAndJoinAll() {
        thumbnailPipeline.suspendAndJoin()
        hdPreviewPipeline.suspendLoading()
    }

    suspend fun closeThumbnailAdmission() {
        thumbnailPipeline.closeAdmission()
    }

    suspend fun activateOnlyHighDefinition(focus: CameraGalleryHDPreviewFocus) {
        mode = CameraGalleryMode.HIGH_DEFINITION_PREVIEW
        hdPreviewPipeline.resume()
        hdPreviewPipeline.activate(focus)
    }

    suspend fun resumeLatestThumbnailViewport() {
        mode = CameraGalleryMode.THUMBNAILS
        thumbnailPipeline.resume()
        if (latestThumbnailViewport.isNotEmpty()) {
            submitThumbnailViewport(latestThumbnailViewport)
        }
    }

    suspend fun resumeMediaPipelines() = resumeLatestThumbnailViewport()

    suspend fun cancelMediaPipelines() {
        thumbnailPipeline.cancelAndJoin()
        hdPreviewPipeline.cancelAndJoin()
        ownedDecodeRuntime.cancelAndJoin()
    }

    fun publishSnapshot(next: CameraGallerySnapshot): Boolean {
        val current = snapshot.identity
        if (next.identity.cameraID != current.cameraID ||
            next.identity.sessionID != current.sessionID ||
            next.identity.catalogGeneration != current.catalogGeneration ||
            next.metadataRevision <= snapshot.metadataRevision
        ) return false
        _currentSnapshot.value = next
        return true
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
        require(snapshot.media.any { it.locator.objectHandle == media.locator.objectHandle }) {
            "media is not part of the published Gallery snapshot"
        }
        require(media.locator.sessionID == snapshot.identity.sessionID) { "media belongs to a stale session" }
        require(media.identity.cameraID == snapshot.identity.cameraID) { "media belongs to another camera" }
    }
}
