package com.camtransfer.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camtransfer.gallery.CameraGalleryHDPreviewMode
import com.camtransfer.gallery.CameraGalleryHDPreviewLoadState
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryPresentation
import com.camtransfer.model.CameraFile
import com.camtransfer.model.ObjectInfo
import com.camtransfer.viewmodel.gallery.GalleryBrowseMode
import com.camtransfer.viewmodel.gallery.GalleryBrowseModeController
import com.camtransfer.viewmodel.gallery.GalleryPreviewStore
import com.camtransfer.viewmodel.gallery.GallerySelectionController
import com.camtransfer.viewmodel.gallery.GalleryThumbnailStore
import com.camtransfer.viewmodel.gallery.HighDefinitionPreviewItem
import com.camtransfer.viewmodel.gallery.HighDefinitionPreviewSessionPolicy
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class BrowseViewModel : ViewModel() {
    private var galleryIntents: CameraGalleryIntentGateway? = null
    private var catalogIdentity: com.camtransfer.runtime.CameraCatalogIdentity? = null
    private var viewportRevision = 0L
    private var latestRequestedViewport: List<Int>? = null
    private var previewDismissInFlight = false
    private var mediaByHandle = emptyMap<Int, com.camtransfer.media.CameraMediaReference>()
    private var projectedCatalog: com.camtransfer.catalog.CameraGallerySnapshot? = null
    private var projectedThumbnails: Map<Long, ByteArray>? = null
    private var projectedDecodedThumbnails: Map<Long, com.camtransfer.gallery.CameraDecodedImage>? = null
    private var projectedHd: com.camtransfer.gallery.CameraGalleryHDPreviewSnapshot? = null
    private val thumbnailStore = GalleryThumbnailStore()
    private val previewStore = GalleryPreviewStore()
    private val selection = GallerySelectionController()
    private val browseMode = GalleryBrowseModeController()

    private val _files = MutableStateFlow<List<CameraFile>>(emptyList())
    val files = _files.asStateFlow()
    private val _objectInfoByHandle = MutableStateFlow<Map<Int, ObjectInfo>>(emptyMap())
    val objectInfoByHandle = _objectInfoByHandle.asStateFlow()
    private val _isLoading = MutableStateFlow(true)
    val isLoading = _isLoading.asStateFlow()
    private val _isLoadingHiddenFormats = MutableStateFlow(false)
    val isLoadingHiddenFormats = _isLoadingHiddenFormats.asStateFlow()
    val browseModeState = browseMode.state
    val selectedHandles = selection.selectedHandles
    val previewImages = previewStore.previewImages
    val loadedPreviewHandles = previewStore.loadedHandles
    val loadingPreviewHandles = previewStore.loadingHandles
    val failedPreviewHandles = previewStore.failedHandles
    private val _highDefinitionPreviewItems = MutableStateFlow<List<HighDefinitionPreviewItem>>(emptyList())
    val highDefinitionPreviewItems = _highDefinitionPreviewItems.asStateFlow()
    private val _runtimeDecodedThumbnails = MutableStateFlow<Map<Int, Bitmap>>(emptyMap())
    val runtimeDecodedThumbnails = _runtimeDecodedThumbnails.asStateFlow()
    private val _runtimeDecodedPreviews = MutableStateFlow<Map<Int, Bitmap>>(emptyMap())
    val runtimeDecodedPreviews = _runtimeDecodedPreviews.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    fun attach(
        presentation: CameraGalleryPresentation,
        intents: CameraGalleryIntentGateway?,
    ) {
        val catalog = presentation.catalog
        if (catalog == null) {
            reset()
            return
        }
        if (catalogIdentity != catalog.identity) {
            selection.clear()
            projectedThumbnails = null
            projectedDecodedThumbnails = null
            projectedHd = null
            _runtimeDecodedThumbnails.value = emptyMap()
            _runtimeDecodedPreviews.value = emptyMap()
            thumbnailStore.clear()
            previewStore.clear()
            viewportRevision = 0L
            latestRequestedViewport = null
        } else if (catalog.metadataRevision < (projectedCatalog?.metadataRevision ?: 0)) {
            return
        }
        val intentsChanged = galleryIntents !== intents
        catalogIdentity = catalog.identity
        galleryIntents = intents
        if (projectedCatalog !== catalog) {
            publishSnapshot(catalog)
            projectedCatalog = catalog
            if (browseMode.state.value.mode == GalleryBrowseMode.HD_PREVIEW) syncHighDefinitionSession()
        }
        _isLoading.value = false
        val thumbnails = presentation.thumbnails
        if (thumbnails.fence == null || thumbnails.fence.catalog == catalog.identity) {
            if (projectedThumbnails !== thumbnails.cache) {
                thumbnailStore.replaceSnapshot(thumbnails.cache.mapKeys { it.key.toInt() })
                projectedThumbnails = thumbnails.cache
            }
            if (projectedDecodedThumbnails !== thumbnails.decodedCache) {
                _runtimeDecodedThumbnails.value = thumbnails.decodedCache.mapNotNull { (handle, decoded) ->
                    decoded.bitmapOrNull()?.let { handle.toInt() to it }
                }.toMap()
                projectedDecodedThumbnails = thumbnails.decodedCache
            }
            thumbnails.terminalFailure?.cause?.message?.let { _error.value = it }
        }
        val hd = presentation.hd?.takeIf { it.catalogIdentity == catalog.identity }
        if (projectedHd !== hd) {
            projectedHd = hd
            val entries = hd?.entries.orEmpty()
            _runtimeDecodedPreviews.value = entries.mapNotNull { (handle, loadState) ->
                (loadState as? CameraGalleryHDPreviewLoadState.Loaded)
                    ?.decoded
                    ?.bitmapOrNull()
                    ?.let { handle.toInt() to it }
            }.toMap()
            previewStore.replaceSnapshot(
                images = entries.mapNotNull { (handle, state) ->
                    (state as? CameraGalleryHDPreviewLoadState.Loaded)?.let { handle.toInt() to it.bytes }
                }.toMap(),
                loading = entries.filterValues { it == CameraGalleryHDPreviewLoadState.Loading }.keys.map { it.toInt() }.toSet(),
                failed = entries.filterValues { it is CameraGalleryHDPreviewLoadState.Failed }.keys.map { it.toInt() }.toSet(),
            )
            hd?.terminalFailure?.message?.let { _error.value = it }
        }
        if (intentsChanged && intents != null && presentation.mode == com.camtransfer.gallery.CameraGalleryMode.THUMBNAILS) {
            latestRequestedViewport?.let(::loadVisibleThumbnails)
        }
    }

    /** Re-issues a runtime-owned thumbnail request for the current catalog. */
    fun reloadGallery() {
        val handles = _files.value.map { it.info.handle }
        if (handles.isNotEmpty()) loadVisibleThumbnails(handles)
    }
    fun cachedThumbnails(): Map<Int, ByteArray> = thumbnailStore.snapshot()
    fun thumbnailState(handle: Int) = thumbnailStore.thumbnailState(handle)

    fun loadVisibleThumbnails(handles: List<Int>) {
        latestRequestedViewport = handles.distinct()
        val current = galleryIntents ?: return
        val nextRevision = ++viewportRevision
        viewModelScope.launch {
            runCatching { current.submitViewport(handles.distinct().map(Integer::toUnsignedLong), nextRevision) }
                .onSuccess { accepted ->
                    if (!accepted && nextRevision == viewportRevision && galleryIntents === current) {
                        _error.value = "Gallery viewport request was rejected"
                    }
                }
                .onFailure { if (galleryIntents === current && nextRevision == viewportRevision) _error.value = it.message }
        }
    }

    fun loadPreviewThumbnails(handles: List<Int>) = loadVisibleThumbnails(handles)

    fun loadPreviewImage(file: CameraFile, displayedFiles: List<CameraFile> = _files.value) {
        val current = galleryIntents ?: return
        val item = mediaByHandle[file.info.handle] ?: return
        if ((item.knownStorageID ?: item.locator.storageID) != Integer.toUnsignedLong(file.info.storageId)) return
        val index = displayedFiles.indexOfFirst { it.info.handle == file.info.handle }
        if (index < 0) return
        val neighbors = displayedFiles.subList((index - 1).coerceAtLeast(0), (index + 2).coerceAtMost(displayedFiles.size))
            .map { Integer.toUnsignedLong(it.info.handle) }
        previewStore.markLoading(file.info.handle)
        viewModelScope.launch {
            runCatching { current.activateHd(Integer.toUnsignedLong(file.info.handle), CameraGalleryHDPreviewMode.FULLSCREEN, neighbors) }
                .onSuccess { accepted ->
                    if (!accepted && galleryIntents === current) {
                        previewStore.clearLoading(file.info.handle)
                        previewStore.markFailed(file.info.handle)
                        _error.value = "HD preview request was rejected"
                    }
                }
                .onFailure {
                    if (galleryIntents !== current) return@onFailure
                    previewStore.clearLoading(file.info.handle)
                    previewStore.markFailed(file.info.handle)
                    _error.value = it.message
                }
        }
    }

    fun dismissPreview(onDismissed: () -> Unit) {
        val current = galleryIntents
        if (current == null) {
            _error.value = "Gallery Runtime is unavailable"
            return
        }
        if (previewDismissInFlight) return
        previewDismissInFlight = true
        viewModelScope.launch {
            try {
                if (current.exitHd()) {
                    onDismissed()
                } else {
                    _error.value = "Preview dismiss was rejected"
                }
            } catch (error: Throwable) {
                _error.value = error.message ?: error::class.java.simpleName
            } finally {
                previewDismissInFlight = false
            }
        }
    }

    fun setBrowseMode(mode: GalleryBrowseMode) {
        val previousMode = browseMode.state.value.mode
        browseMode.setMode(mode)
        if (mode == GalleryBrowseMode.HD_PREVIEW) {
            syncHighDefinitionSession()
        } else {
            galleryIntents?.let { intents ->
                viewModelScope.launch {
                    runCatching { intents.exitHd() }
                        .onSuccess { accepted ->
                            if (!accepted && browseMode.state.value.mode == mode) {
                                browseMode.setMode(previousMode)
                                _error.value = "HD preview exit was rejected"
                            }
                        }
                        .onFailure { error ->
                            if (browseMode.state.value.mode == mode) browseMode.setMode(previousMode)
                            _error.value = error.message
                        }
                }
            }
        }
    }

    fun setHighDefinitionPreviewDate(date: LocalDate) {
        browseMode.setHighDefinitionDate(date)
        syncHighDefinitionSession()
    }

    fun syncHighDefinitionSession() {
        val date = browseMode.state.value.highDefinitionDate
        _highDefinitionPreviewItems.value = HighDefinitionPreviewSessionPolicy.previewItemsForDate(_files.value, date)
    }

    fun prioritizeHighDefinitionPreviewVisibleHandles(handles: List<Int>) {
        val current = galleryIntents ?: return
        val visible = handles.distinct().filter { it in mediaByHandle }
        if (visible.isEmpty()) return
        viewModelScope.launch {
            runCatching { current.submitHdViewport(visible.map(Integer::toUnsignedLong)) }
                .onSuccess { accepted ->
                    if (!accepted && galleryIntents === current) {
                        visible.forEach { previewStore.clearLoading(it); previewStore.markFailed(it) }
                    }
                }
                .onFailure { if (galleryIntents === current) visible.forEach(previewStore::markFailed) }
        }
    }

    fun toggleSelection(handle: Int) = selection.toggle(handle)
    fun selectHandles(handles: Set<Int>) = selection.selectHandles(handles)
    fun clearSelection() = selection.clear()

    fun reset() {
        galleryIntents = null
        catalogIdentity = null
        viewportRevision = 0L
        latestRequestedViewport = null
        previewDismissInFlight = false
        mediaByHandle = emptyMap()
        projectedCatalog = null
        projectedThumbnails = null
        projectedDecodedThumbnails = null
        projectedHd = null
        _isLoading.value = true
        _files.value = emptyList()
        _objectInfoByHandle.value = emptyMap()
        _highDefinitionPreviewItems.value = emptyList()
        thumbnailStore.clear()
        previewStore.clear()
        _runtimeDecodedThumbnails.value = emptyMap()
        _runtimeDecodedPreviews.value = emptyMap()
        selection.clear()
        browseMode.reset()
        _error.value = null
    }

    private fun publishSnapshot(snapshot: com.camtransfer.catalog.CameraGallerySnapshot) {
        mediaByHandle = snapshot.media.associateBy { it.locator.objectHandle.toInt() }
        val nextFiles = snapshot.media.map { media ->
            CameraFile(media.toObjectInfo(), formatHints = media.formatHints)
        }
        _files.value = nextFiles
        _objectInfoByHandle.value = nextFiles.associate { it.info.handle to it.info }
        _error.value = null
    }

    private fun com.camtransfer.media.CameraMediaReference.toObjectInfo() = ObjectInfo(
        handle = locator.objectHandle.toUInt().toInt(),
        storageId = (knownStorageID ?: locator.storageID).toUInt().toInt(),
        format = identity.format,
        compressedSize = identity.size.coerceAtMost(UInt.MAX_VALUE.toLong()).toUInt().toInt(),
        thumbFormat = 0,
        thumbCompressedSize = 0,
        thumbPixWidth = 0,
        thumbPixHeight = 0,
        imagePixWidth = displayMetadata.imagePixelWidth,
        imagePixHeight = displayMetadata.imagePixelHeight,
        parentObject = displayMetadata.parentObject,
        filename = identity.filename,
        captureDate = identity.captureDate,
        orientation = displayMetadata.orientation,
    )
}
