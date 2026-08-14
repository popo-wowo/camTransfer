package com.camtransfer.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.gallery.CameraGalleryHDPreviewFocus
import com.camtransfer.gallery.CameraGalleryHDPreviewMode
import com.camtransfer.gallery.CameraGalleryHDPreviewLoadState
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
import kotlinx.coroutines.Job

class BrowseViewModel : ViewModel() {
    private var gallery: CameraGallerySession? = null
    private var snapshotCollectionJob: Job? = null
    private var thumbnailCollectionJob: Job? = null
    private var hdPreviewCollectionJob: Job? = null
    private var mediaByHandle = emptyMap<Int, com.camtransfer.media.CameraMediaReference>()
    private val thumbnailStore = GalleryThumbnailStore()
    private val thumbnailLoadsInFlight = mutableSetOf<Int>()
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
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    fun attach(session: CameraGallerySession?) {
        snapshotCollectionJob?.cancel()
        thumbnailCollectionJob?.cancel()
        hdPreviewCollectionJob?.cancel()
        snapshotCollectionJob = null
        thumbnailCollectionJob = null
        hdPreviewCollectionJob = null
        synchronized(thumbnailLoadsInFlight) { thumbnailLoadsInFlight.clear() }
        gallery = session
        if (session == null) {
            reset()
            return
        }
        publishSnapshot(session.currentSnapshot.value)
        snapshotCollectionJob = viewModelScope.launch {
            session.currentSnapshot.collect(::publishSnapshot)
        }
        thumbnailCollectionJob = viewModelScope.launch {
            session.thumbnailPipelineState.collect { state ->
                state.cache.forEach { (handle, bytes) -> thumbnailStore.put(handle.toInt(), bytes) }
                state.terminalFailure?.cause?.message?.let { _error.value = it }
            }
        }
        hdPreviewCollectionJob = viewModelScope.launch {
            session.hdPreviewPipelineState.collect { state ->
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
    }

    fun loadFilesIfNeeded() = Unit
    fun loadFiles() = Unit
    fun resumeGalleryLoadingAfterTransfer() = Unit
    fun cachedThumbnails(): Map<Int, ByteArray> = thumbnailStore.snapshot()
    fun thumbnailState(handle: Int) = thumbnailStore.thumbnailState(handle)

    fun loadVisibleThumbnails(handles: List<Int>) {
        val current = gallery ?: return
        val media = handles.distinct().mapNotNull(mediaByHandle::get)
        viewModelScope.launch {
            runCatching { current.submitThumbnailViewport(media) }
                .onFailure { _error.value = it.message }
        }
    }

    fun loadPreviewThumbnails(handles: List<Int>) = loadVisibleThumbnails(handles)

    fun loadPreviewImage(file: CameraFile) {
        val current = gallery ?: return
        val media = mediaByHandle[file.info.handle] ?: return
        previewStore.markLoading(file.info.handle)
        viewModelScope.launch {
            runCatching {
                current.activateHighDefinitionFocus(
                    CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media),
                )
            }
                .onFailure { previewStore.markFailed(file.info.handle); _error.value = it.message }
        }
    }

    fun setBrowseMode(mode: GalleryBrowseMode) {
        browseMode.setMode(mode)
        if (mode == GalleryBrowseMode.HD_PREVIEW) syncHighDefinitionSession()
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
        val current = gallery ?: return
        val ordered = handles.distinct().mapNotNull(mediaByHandle::get)
        val currentMedia = ordered.firstOrNull() ?: return
        viewModelScope.launch {
            runCatching {
                current.activateHighDefinitionFocus(
                    CameraGalleryHDPreviewFocus(
                        mode = CameraGalleryHDPreviewMode.FULLSCREEN,
                        current = currentMedia,
                        next = ordered.getOrNull(1),
                        previous = ordered.getOrNull(2),
                    ),
                )
            }.onFailure { previewStore.markFailed(currentMedia.locator.objectHandle.toInt()) }
        }
    }

    fun toggleSelection(handle: Int) = selection.toggle(handle)
    fun selectHandles(handles: Set<Int>) = selection.selectHandles(handles)
    fun clearSelection() = selection.clear()

    fun reset() {
        snapshotCollectionJob?.cancel()
        thumbnailCollectionJob?.cancel()
        hdPreviewCollectionJob?.cancel()
        snapshotCollectionJob = null
        thumbnailCollectionJob = null
        hdPreviewCollectionJob = null
        gallery = null
        mediaByHandle = emptyMap()
        _files.value = emptyList()
        _objectInfoByHandle.value = emptyMap()
        _highDefinitionPreviewItems.value = emptyList()
        thumbnailStore.clear()
        synchronized(thumbnailLoadsInFlight) { thumbnailLoadsInFlight.clear() }
        previewStore.clear()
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
        imagePixWidth = 0,
        imagePixHeight = 0,
        parentObject = 0,
        filename = identity.filename,
        captureDate = identity.captureDate,
    )
}
