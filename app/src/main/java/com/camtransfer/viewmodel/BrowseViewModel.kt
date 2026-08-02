package com.camtransfer.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camtransfer.gallery.CameraGalleryMode
import com.camtransfer.gallery.CameraGallerySession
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
    private var gallery: CameraGallerySession? = null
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
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    fun attach(session: CameraGallerySession?) {
        gallery = session
        if (session == null) {
            reset()
            return
        }
        mediaByHandle = session.snapshot.media.associateBy { it.locator.objectHandle.toInt() }
        val nextFiles = session.snapshot.media.map { media -> CameraFile(media.toObjectInfo()) }
        _files.value = nextFiles
        _objectInfoByHandle.value = nextFiles.associate { it.info.handle to it.info }
        _error.value = null
    }

    fun loadFilesIfNeeded() = Unit
    fun loadFiles() = Unit
    fun resumeGalleryLoadingAfterTransfer() = Unit
    fun cachedThumbnails(): Map<Int, ByteArray> = thumbnailStore.snapshot()
    fun thumbnailState(handle: Int) = thumbnailStore.thumbnailState(handle)

    fun loadVisibleThumbnails(handles: List<Int>) {
        val current = gallery ?: return
        current.setMode(CameraGalleryMode.THUMBNAILS)
        handles.distinct().forEach { handle ->
            val media = mediaByHandle[handle] ?: return@forEach
            if (thumbnailStore.hasThumbnail(handle)) return@forEach
            viewModelScope.launch {
                runCatching { current.loadThumbnail(media) }
                    .onSuccess { published ->
                        if (published) current.thumbnails.value[media.locator.objectHandle]?.let {
                            thumbnailStore.put(handle, it)
                        }
                    }
                    .onFailure { _error.value = it.message }
            }
        }
    }

    fun loadPreviewThumbnails(handles: List<Int>) = loadVisibleThumbnails(handles)

    fun loadPreviewImage(file: CameraFile) {
        val current = gallery ?: return
        val media = mediaByHandle[file.info.handle] ?: return
        previewStore.markLoading(file.info.handle)
        viewModelScope.launch {
            runCatching { current.loadExplicitPreview(media) }
                .onSuccess { bytes ->
                    previewStore.clearLoading(file.info.handle)
                    previewStore.markLoaded(file.info.handle, bytes)
                }
                .onFailure { previewStore.markFailed(file.info.handle); _error.value = it.message }
        }
    }

    fun setBrowseMode(mode: GalleryBrowseMode) {
        browseMode.setMode(mode)
        gallery?.setMode(
            if (mode == GalleryBrowseMode.HD_PREVIEW) CameraGalleryMode.HIGH_DEFINITION_PREVIEW
            else CameraGalleryMode.THUMBNAILS,
        )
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
        current.setMode(CameraGalleryMode.HIGH_DEFINITION_PREVIEW)
        handles.distinct().forEach { handle ->
            val media = mediaByHandle[handle] ?: return@forEach
            viewModelScope.launch {
                runCatching { current.loadHighDefinitionPreview(media) }
                    .onSuccess { published ->
                        if (published) current.highDefinitionPreviews.value[media.locator.objectHandle]?.let {
                            previewStore.markLoaded(handle, it)
                        }
                    }
                    .onFailure { previewStore.markFailed(handle) }
            }
        }
    }

    fun toggleSelection(handle: Int) = selection.toggle(handle)
    fun selectHandles(handles: Set<Int>) = selection.selectHandles(handles)
    fun clearSelection() = selection.clear()

    fun reset() {
        gallery = null
        mediaByHandle = emptyMap()
        _files.value = emptyList()
        _objectInfoByHandle.value = emptyMap()
        _highDefinitionPreviewItems.value = emptyList()
        thumbnailStore.clear()
        previewStore.clear()
        selection.clear()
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
