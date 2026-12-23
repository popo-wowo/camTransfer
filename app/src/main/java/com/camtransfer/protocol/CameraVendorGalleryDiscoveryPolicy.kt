package com.camtransfer.protocol

object CameraVendorGalleryDiscoveryPolicy {
    const val INITIAL_LARGE_GALLERY_HANDLE_LIMIT = 200
    const val MAX_STANDARD_OBJECT_INFO_PROBE_COUNT = 300
    private const val LARGE_GALLERY_THRESHOLD = 500

    fun shouldIncludeStandardEnumeration(specifiedHandleCount: Int): Boolean =
        specifiedHandleCount in 1..LARGE_GALLERY_THRESHOLD

    fun shouldProbeStandardWhenNoExtendedStill(hasExtendedStill: Boolean): Boolean =
        !hasExtendedStill

    fun initialSpecifiedHandles(specifiedHandles: List<Int>): List<Int> {
        val sorted = specifiedHandles.distinct().sortedDescending()
        if (sorted.size <= LARGE_GALLERY_THRESHOLD) return sorted
        return sorted.take(INITIAL_LARGE_GALLERY_HANDLE_LIMIT)
    }

    fun initialPlaceholderHandles(specifiedHandles: List<Int>): List<Int> =
        specifiedHandles.distinct()

    fun requireCompleteAuthoritativeEvidence(
        handles: List<Int>,
        expectedHandleCount: Int?,
        countsByDate: List<CameraVendorObjectCountByDate>,
    ) {
        require(expectedHandleCount != null) { "D620 count is missing" }
        require(expectedHandleCount >= 0) { "D620 count is negative" }
        require(handles.size == expectedHandleCount) {
            "D621 handle count=${handles.size} differs from D620 count=$expectedHandleCount"
        }
        require(handles.distinct().size == handles.size) { "D621 contains duplicate handles" }
        require(countsByDate.isNotEmpty() || expectedHandleCount == 0) {
            "date-group evidence is missing for non-empty Catalog"
        }
        require(countsByDate.all { it.numberOfImages >= 0 }) {
            "date-group evidence contains a negative count"
        }
        require(countsByDate.sumOf { it.numberOfImages } == expectedHandleCount) {
            "date-group total=${countsByDate.sumOf { it.numberOfImages }} differs from D620 count=$expectedHandleCount"
        }
    }

    fun captureDatesByHandle(
        specifiedHandles: List<Int>,
        countsByDate: List<CameraVendorObjectCountByDate>,
    ): Map<Int, String> {
        if (specifiedHandles.isEmpty() || countsByDate.isEmpty()) return emptyMap()
        val handles = initialPlaceholderHandles(specifiedHandles)
        val result = mutableMapOf<Int, String>()
        var handleIndex = 0
        for (dateCount in countsByDate) {
            repeat(dateCount.numberOfImages) {
                val handle = handles.getOrNull(handleIndex) ?: return result
                result[handle] = dateCount.dateValue
                handleIndex++
            }
        }
        return result
    }

    fun isLargeGallery(specifiedHandleCount: Int): Boolean =
        specifiedHandleCount > LARGE_GALLERY_THRESHOLD
}
