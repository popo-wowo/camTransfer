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
    private var previewDismissInFlight = false
    private var mediaByHandle = emptyMap<Int, com.camtransfer.media.CameraMediaReference>()
    private val thumbnailStore = GalleryThumbnailStore()
    private val previewStore = GalleryPreviewStore()
    private val selection = GallerySelectionController()
    private val browseMode = GalleryBrowseModeController()

    private val _files = MutableStateFlow<List<CameraFile>>(emptyList())
    val files = _files.asStateFlow()
    private val _objectInfoByHandle = MutableStateFlow<Map<Int, ObjectInfo>>(emptyMap())
    val objectInfoByHandle = _objectInfoByHandle.asStateFlow()
    private val _isLoading = MutableStateFlow(false)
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
        if (!catalogIdentity.sameCatalogGeneration(catalog.identity)) {
            thumbnailStore.clear()
            previewStore.clear()
            viewportRevision = 0L
        }
        catalogIdentity = catalog.identity
        galleryIntents = intents
        publishSnapshot(catalog)
        presentation.thumbnails.cache.forEach { (handle, bytes) ->
            thumbnailStore.put(handle.toInt(), bytes)
        }
        _runtimeDecodedThumbnails.value = presentation.thumbnails.decodedCache.mapNotNull { (handle, decoded) ->
            decoded.bitmapOrNull()?.let { handle.toInt() to it }
        }.toMap()
        presentation.thumbnails.terminalFailure?.cause?.message?.let { _error.value = it }
        presentation.hd?.let { state ->
            _runtimeDecodedPreviews.value = state.entries.mapNotNull { (handle, loadState) ->
                (loadState as? CameraGalleryHDPreviewLoadState.Loaded)
                    ?.decoded
                    ?.bitmapOrNull()
                    ?.let { handle.toInt() to it }
            }.toMap()
            state.entries.forEach { (handle, loadState) ->
                when (loadState) {
                    CameraGalleryHDPreviewLoadState.Loading -> previewStore.markLoading(handle.toInt())
                    is CameraGalleryHDPreviewLoadState.Loaded -> {
                        previewStore.clearLoading(handle.toInt())
                        previewStore.markLoaded(handle.toInt(), loadState.bytes)
                    }
                    is CameraGalleryHDPreviewLoadState.Failed -> {
                        previewStore.clearLoading(handle.toInt())
                        previewStore.markFailed(handle.toInt())
                    }
                }
            }
            state.terminalFailure?.message?.let { _error.value = it }
        }
    }

    fun loadFilesIfNeeded() = Unit
    fun loadFiles() = Unit
    fun resumeGalleryLoadingAfterTransfer() = Unit
    fun cachedThumbnails(): Map<Int, ByteArray> = thumbnailStore.snapshot()
    fun thumbnailState(handle: Int) = thumbnailStore.thumbnailState(handle)

    fun loadVisibleThumbnails(handles: List<Int>) {
        val current = galleryIntents ?: return
        val nextRevision = ++viewportRevision
        viewModelScope.launch {
            runCatching { current.submitViewport(handles.distinct().map(Int::toLong), nextRevision) }
                .onSuccess { accepted ->
                    if (!accepted) _error.value = "Gallery viewport request was rejected"
                }
                .onFailure { _error.value = it.message }
        }
    }

    fun loadPreviewThumbnails(handles: List<Int>) = loadVisibleThumbnails(handles)

    fun loadPreviewImage(file: CameraFile) {
        val current = galleryIntents ?: return
        if (mediaByHandle[file.info.handle] == null) return
        previewStore.markLoading(file.info.handle)
        viewModelScope.launch {
            runCatching { current.activateHd(file.info.handle.toLong(), CameraGalleryHDPreviewMode.LIST) }
                .onSuccess { accepted ->
                    if (!accepted) {
                        previewStore.clearLoading(file.info.handle)
                        previewStore.markFailed(file.info.handle)
                        _error.value = "HD preview request was rejected"
                    }
                }
                .onFailure {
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
        val currentHandle = handles.distinct().firstOrNull { it in mediaByHandle } ?: return
        viewModelScope.launch {
            runCatching { current.activateHd(currentHandle.toLong(), CameraGalleryHDPreviewMode.FULLSCREEN) }
                .onSuccess { accepted ->
                    if (!accepted) {
                        previewStore.clearLoading(currentHandle)
                        previewStore.markFailed(currentHandle)
                    }
                }
                .onFailure { previewStore.markFailed(currentHandle) }
        }
    }

    fun toggleSelection(handle: Int) = selection.toggle(handle)
    fun selectHandles(handles: Set<Int>) = selection.selectHandles(handles)
    fun clearSelection() = selection.clear()

    fun reset() {
        galleryIntents = null
        catalogIdentity = null
        viewportRevision = 0L
        previewDismissInFlight = false
        mediaByHandle = emptyMap()
        _files.value = emptyList()
        _objectInfoByHandle.value = emptyMap()
        _highDefinitionPreviewItems.value = emptyList()
        thumbnailStore.clear()
        previewStore.clear()
        _runtimeDecodedThumbnails.value = emptyMap()
        _runtimeDecodedPreviews.value = emptyMap()
        selection.clear()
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
        storageId = locator.storageID.toUInt().toInt(),
        format = identity.format,
        compressedSize = identity.size.coerceAtMost(UInt.MAX_VALUE.toLong()).toUInt().toInt(),
        thumbFormat = 0,
        thumbCompressedSize = 0,
        thumbPixWidth = 0,
        thumbPixHeight = 0,
        imagePixWidth = displayMetadata.imagePixelWidth,
        imagePixHeight = displayMetadata.imagePixelHeight,
        parentObject = 0,
        filename = identity.filename,
        captureDate = identity.captureDate,
        orientation = displayMetadata.orientation,
    )

    private fun com.camtransfer.runtime.CameraCatalogIdentity?.sameCatalogGeneration(
        other: com.camtransfer.runtime.CameraCatalogIdentity,
    ): Boolean = this != null &&
        cameraID == other.cameraID &&
        sessionID == other.sessionID &&
        catalogGeneration == other.catalogGeneration
}
