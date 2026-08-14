package com.camtransfer.gallery

internal class CameraGalleryHDPreviewLruCache(
    private val maxEntries: Int = 30,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val entries = object : LinkedHashMap<Long, ByteArray>(maxEntries, 0.75f, true) {}

    val size: Int
        @Synchronized get() = entries.size

    @Synchronized
    fun get(handle: Long): ByteArray? = entries[handle]?.copyOf()

    @Synchronized
    fun put(handle: Long, bytes: ByteArray): Long? {
        entries[handle] = bytes.copyOf()
        if (entries.size <= maxEntries) return null
        return entries.entries.iterator().let { iterator ->
            val evicted = iterator.next().key
            iterator.remove()
            evicted
        }
    }

    @Synchronized
    fun clear() = entries.clear()
}
