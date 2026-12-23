package com.camtransfer.download

internal enum class MediaStoreCollectionKind {
    IMAGES,
    VIDEO,
    DOWNLOADS,
}

internal data class MediaStoreTarget(
    val collection: MediaStoreCollectionKind,
    val relativePath: String,
)

internal object MediaStoreCollectionPolicy {
    fun target(displayName: String, mimeType: String): MediaStoreTarget {
        val normalizedMime = mimeType.trim().lowercase()
        val extension = displayName.substringAfterLast('.', "").lowercase()
        return when {
            normalizedMime.startsWith("image/") || extension in IMAGE_EXTENSIONS ->
                MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer")
            normalizedMime.startsWith("video/") || extension in VIDEO_EXTENSIONS ->
                MediaStoreTarget(MediaStoreCollectionKind.VIDEO, "Movies/CamTransfer")
            else ->
                MediaStoreTarget(MediaStoreCollectionKind.DOWNLOADS, "Download/CamTransfer")
        }
    }

    fun inferredMimeType(displayName: String): String = when (displayName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "heif", "heic", "hif" -> "image/heif"
        "raf" -> "image/x-fuji-raf"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mov" -> "video/quicktime"
        "mp4", "m4v" -> "video/mp4"
        else -> "application/octet-stream"
    }

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "heif", "heic", "hif", "raf", "png", "webp")
    private val VIDEO_EXTENSIONS = setOf("mov", "mp4", "m4v")
}
