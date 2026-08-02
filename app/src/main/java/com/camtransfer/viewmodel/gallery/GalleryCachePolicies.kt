package com.camtransfer.viewmodel.gallery

import com.camtransfer.model.CameraFile
import com.camtransfer.model.CameraFileFormatHint
import java.io.File
import kotlinx.coroutines.CancellationException

internal class ThumbnailLoadQueue {
    private val handles = ArrayDeque<Int>()
    private val pendingHandles = mutableSetOf<Int>()
    private val protectedHandles = mutableSetOf<Int>()
    val pendingCount: Int @Synchronized get() = handles.size
    val trackedCount: Int @Synchronized get() = pendingHandles.size

    @Synchronized fun offer(handle: Int): Boolean {
        if (!pendingHandles.add(handle)) return false
        handles.addLast(handle)
        return true
    }
    @Synchronized fun offerProtected(handle: Int): Boolean {
        if (!offer(handle)) return false
        protectedHandles.add(handle)
        return true
    }
    @Synchronized fun poll(): Int? = handles.removeFirstOrNull()
    @Synchronized fun finish(handle: Int) { pendingHandles.remove(handle); protectedHandles.remove(handle) }
    @Synchronized fun protect(handles: Set<Int>) { protectedHandles.addAll(handles.filter { it in pendingHandles }) }
    @Synchronized fun retain(allowedHandles: Set<Int>) {
        if (allowedHandles.isEmpty()) return
        val retained = allowedHandles + protectedHandles
        val next = handles.filter { it in retained }
        handles.clear(); next.forEach(handles::addLast)
        pendingHandles.retainAll(retained); protectedHandles.retainAll(pendingHandles)
    }
    @Synchronized fun retainInOrder(orderedAllowedHandles: List<Int>) {
        if (orderedAllowedHandles.isEmpty()) return
        val allowed = orderedAllowedHandles.toSet()
        val retained = allowed + protectedHandles
        val visible = orderedAllowedHandles.distinct().filter { it in pendingHandles }
        val protected = handles.filter { it in protectedHandles && it !in allowed }
        handles.clear(); (visible + protected).forEach(handles::addLast)
        pendingHandles.retainAll(retained); protectedHandles.retainAll(pendingHandles)
    }
    @Synchronized fun clear() { handles.clear(); pendingHandles.clear(); protectedHandles.clear() }
}

internal object ThumbnailLoadPolicy {
    const val MAX_CONCURRENT_WORKERS = 1
    fun shouldStartWorker(activeWorkers: Int, pendingHandles: Int): Boolean =
        pendingHandles > 0 && activeWorkers < MAX_CONCURRENT_WORKERS
}

internal class ThumbnailMemoryCache(private val maxEntries: Int = MAX_CACHED_THUMBNAILS) {
    private val entries = LinkedHashMap<Int, ByteArray>(maxEntries, 0.75f, true)
    @Synchronized fun put(handle: Int, thumbnail: ByteArray) {
        entries.remove(handle); entries[handle] = thumbnail
        while (entries.size > maxEntries) entries.remove(entries.keys.firstOrNull() ?: return)
    }
    @Synchronized fun snapshot(): Map<Int, ByteArray> = entries.toMap()
    @Synchronized fun clear() = entries.clear()
    companion object { const val MAX_CACHED_THUMBNAILS = 300 }
}

internal object ThumbnailDiskCachePolicy {
    private const val TRIM_EVERY_WRITES = 32
    private val UnsafeFileNameChars = Regex("""[^A-Za-z0-9._-]""")
    fun fileFor(cacheDir: File, handle: Int, file: CameraFile?): File {
        val info = file?.info
        val safeName = listOf(handle, info?.format ?: 0, info?.compressedSize ?: 0, info?.filename.orEmpty())
            .joinToString("-").replace(UnsafeFileNameChars, "_").take(140).ifBlank { handle.toString() }
        return File(File(cacheDir, "thumbnail-disk-cache"), "$safeName.bin")
    }
    fun shouldTrimAfterWrite(writeCount: Int): Boolean = writeCount > 0 && writeCount % TRIM_EVERY_WRITES == 0
}

internal object GalleryPreviewFullImageLoadPolicy {
    fun shouldRequestFullImagePreview(
        file: CameraFile,
        hasPreviewImage: Boolean,
        isAlreadyLoading: Boolean,
        force: Boolean,
    ): Boolean {
        if (hasPreviewImage && !force) return false
        if (isAlreadyLoading) return false
        return supportsHighDefinitionPreview(file)
    }
    fun supportsHighDefinitionPreview(file: CameraFile): Boolean = file.info.isJpeg || file.info.isHeif ||
        CameraFileFormatHint.JPG in file.formatHints || CameraFileFormatHint.HEIF in file.formatHints
}

internal object GalleryPreviewFailurePolicy {
    fun shouldMarkFailed(error: Throwable): Boolean = error !is CancellationException
}

internal data class GalleryPreviewDiskCacheEntry(
    val fileName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isActiveWindow: Boolean,
)

internal object GalleryPreviewDiskCachePolicy {
    const val MAX_TOTAL_BYTES: Long = 300L * 1024L * 1024L
    fun filesToDelete(entries: List<GalleryPreviewDiskCacheEntry>, maxTotalBytes: Long = MAX_TOTAL_BYTES): Set<String> {
        var total = entries.sumOf { it.sizeBytes }
        if (total <= maxTotalBytes) return emptySet()
        val deleted = linkedSetOf<String>()
        entries.sortedWith(compareBy<GalleryPreviewDiskCacheEntry> { it.isActiveWindow }.thenBy { it.lastModifiedMs })
            .forEach { entry ->
                if (total <= maxTotalBytes) return@forEach
                deleted += entry.fileName
                total -= entry.sizeBytes
            }
        return deleted
    }
}
