package com.camtransfer.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorGalleryDiscoveryPolicyTest {
    @Test
    fun wrappedDateGroupTotalCannotValidateAnIncompleteCatalog() {
        val result = runCatching {
            CameraVendorGalleryDiscoveryPolicy.requireCompleteAuthoritativeEvidence(
                listOf(7), 1, listOf(CameraVendorObjectCountByDate("20260620", Int.MAX_VALUE),
                    CameraVendorObjectCountByDate("20260619", Int.MAX_VALUE), CameraVendorObjectCountByDate("20260618", 3)),
            )
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun placeholderHandlesPreserveCameraSpecifiedOrderWithoutWaitingForObjectInfo() {
        val handles = listOf(1267, 1268, 1265, 1266, 1263, 1264)

        val initial = CameraVendorGalleryDiscoveryPolicy.initialPlaceholderHandles(handles)

        assertEquals(handles, initial)
    }

    @Test
    fun mapsDateCountsOntoSpecifiedHandlesInNewestOrder() {
        val handles = listOf(13, 14, 11, 12, 10)
        val dates = listOf(
            CameraVendorObjectCountByDate(dateValue = "20260620", numberOfImages = 2),
            CameraVendorObjectCountByDate(dateValue = "20260619", numberOfImages = 3),
        )

        val result = CameraVendorGalleryDiscoveryPolicy.captureDatesByHandle(handles, dates)

        assertEquals("20260620", result[13])
        assertEquals("20260620", result[14])
        assertEquals("20260619", result[11])
        assertEquals("20260619", result[12])
        assertEquals("20260619", result[10])
    }

    @Test
    fun stopsDateMappingWhenDateCountsExceedAvailableHandles() {
        val result = CameraVendorGalleryDiscoveryPolicy.captureDatesByHandle(
            specifiedHandles = listOf(1, 2),
            countsByDate = listOf(CameraVendorObjectCountByDate("20260620", 3)),
        )

        assertEquals(mapOf(2 to "20260620", 1 to "20260620"), result)
    }

    @Test
    fun authoritativeCatalogEvidenceRejectsDateGroupCountMismatch() {
        val failure = runCatching {
            CameraVendorGalleryDiscoveryPolicy.requireCompleteAuthoritativeEvidence(
                handles = listOf(13, 14, 11),
                expectedHandleCount = 3,
                countsByDate = listOf(
                    CameraVendorObjectCountByDate("20260620", 2),
                ),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("date-group total"))
    }

    @Test
    fun authoritativeCatalogEvidenceAcceptsEveryHandleWithoutAnyPresentationCap() {
        val handles = (2_435 downTo 1).toList()

        CameraVendorGalleryDiscoveryPolicy.requireCompleteAuthoritativeEvidence(
            handles = handles,
            expectedHandleCount = handles.size,
            countsByDate = listOf(CameraVendorObjectCountByDate("20260813", handles.size)),
        )

        assertEquals(2_435, CameraVendorGalleryDiscoveryPolicy.initialPlaceholderHandles(handles).size)
    }
}
