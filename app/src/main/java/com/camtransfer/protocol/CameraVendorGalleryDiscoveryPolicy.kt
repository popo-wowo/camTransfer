package com.camtransfer.protocol

object CameraVendorGalleryDiscoveryPolicy {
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
        val total = countsByDate.sumOf { it.numberOfImages.toLong() }
        require(total == expectedHandleCount.toLong()) {
            "date-group total=$total differs from D620 count=$expectedHandleCount"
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
}
