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
        return when {
            normalizedMime.startsWith("image/") ->
                MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer")
            normalizedMime.startsWith("video/") ->
                MediaStoreTarget(MediaStoreCollectionKind.VIDEO, "Movies/CamTransfer")
            else ->
                MediaStoreTarget(MediaStoreCollectionKind.DOWNLOADS, "Download/CamTransfer")
        }
    }
}
