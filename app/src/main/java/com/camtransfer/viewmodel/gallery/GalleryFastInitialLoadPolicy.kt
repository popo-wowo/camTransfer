package com.camtransfer.viewmodel.gallery

import com.camtransfer.model.CameraFile
import com.camtransfer.model.ObjectInfo
import com.camtransfer.protocol.PtpObjectFormat

internal object GalleryFileLoadPolicy {
    fun shouldLoad(
        currentSource: Any,
        loadedSource: Any?,
        isLoading: Boolean,
        lastLoadFailed: Boolean,
    ): Boolean {
        if (isLoading) return false
        if (lastLoadFailed) return true
        return currentSource !== loadedSource
    }
}

internal object GalleryFastInitialLoadPolicy {
    const val MAX_INITIAL_THUMBNAIL_REQUESTS = 8
    const val FULL_OBJECT_INFO_AFTER_PLACEHOLDERS_DELAY_MS = 3_000L
    const val FULL_OBJECT_INFO_WAIT_FOR_THUMBNAILS_DELAY_MS = 50L
    const val INCREMENTAL_METADATA_BATCH_SIZE = 12
    private const val LARGE_GALLERY_PLACEHOLDER_COUNT = 500

    fun shouldPublishInitialFiles(currentFiles: List<CameraFile>, initialFiles: List<CameraFile>): Boolean =
        currentFiles.isEmpty() && initialFiles.isNotEmpty()

    fun shouldDeferFullObjectInfoUntilAfterThumbnails(initialFileCount: Int): Boolean =
        initialFileCount >= LARGE_GALLERY_PLACEHOLDER_COUNT

    fun shouldContinueFullObjectInfoAfterInitialPlaceholders(initialFileCount: Int): Boolean =
        initialFileCount > 0

    fun shouldWaitForThumbnailDrainBeforeFullObjectInfo(hasActiveThumbnailWork: Boolean): Boolean =
        hasActiveThumbnailWork

    fun shouldPublishIncrementalMetadataBatch(resolvedCount: Int, isFinalBatch: Boolean): Boolean =
        isFinalBatch || resolvedCount >= INCREMENTAL_METADATA_BATCH_SIZE

    fun shouldResumeFullObjectInfoAfterExclusiveOperation(
        files: List<CameraFile>,
        objectInfoByHandle: Map<Int, ObjectInfo> = emptyMap(),
    ): Boolean = GalleryCatalogMergePolicy.handlesNeedingMetadata(files, objectInfoByHandle).isNotEmpty()

    fun handlesNeedingFullObjectInfo(files: List<CameraFile>): List<Int> =
        files.filter(::needsFullObjectInfo).map { it.info.handle }

    fun needsFullObjectInfo(file: CameraFile): Boolean =
        file.info.format == PtpObjectFormat.UNDEFINED ||
            file.info.compressedSize <= 0 ||
            file.info.filename.startsWith("0x", ignoreCase = true)

    fun shouldPublishResolvedMetadata(file: CameraFile): Boolean = !file.info.isFolder

    fun shouldLoadThumbnail(
        isTransferPreparingOrActive: Boolean = false,
        isLoadingFullObjectInfo: Boolean,
        hasThumbnail: Boolean,
        activeOrPendingThumbnailCount: Int,
        isExplicitVisibleWindow: Boolean = false,
    ): Boolean = !isTransferPreparingOrActive &&
        !hasThumbnail &&
        !(
            isLoadingFullObjectInfo &&
                !isExplicitVisibleWindow &&
                activeOrPendingThumbnailCount >= MAX_INITIAL_THUMBNAIL_REQUESTS
            )
}
