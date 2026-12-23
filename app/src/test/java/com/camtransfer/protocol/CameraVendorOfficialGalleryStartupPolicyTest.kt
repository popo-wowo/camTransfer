package com.camtransfer.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorOfficialGalleryStartupPolicyTest {

    @Test
    fun officialConnectionStageDoesNotPreloadGalleryObjects() {
        val steps = CameraVendorOfficialGalleryStartupPolicy.connectionStageOperations()

        assertTrue(steps.contains(CameraVendorOfficialGalleryStartupOperation.SetFunctionMode))
        assertTrue(steps.contains(CameraVendorOfficialGalleryStartupOperation.SetFunctionVersion))
        assertFalse(steps.contains(CameraVendorOfficialGalleryStartupOperation.GetLatestObjectInfo))
        assertFalse(steps.contains(CameraVendorOfficialGalleryStartupOperation.GetExtensionThumb))
        assertFalse(steps.contains(CameraVendorOfficialGalleryStartupOperation.GetSpecifiedObjectHandles))
    }

    @Test
    fun functionVersionUsesReturnedLittleEndianValue() {
        assertEquals(
            3,
            CameraVendorOfficialGalleryStartupPolicy.functionVersion(byteArrayOf(0x03, 0x00, 0x00, 0x00)),
        )
    }

    @Test
    fun selectedFunctionVersionFollowsMatchingCameraVersionWithinAppLimit() {
        assertEquals(1, CameraVendorOfficialGalleryStartupPolicy.selectFunctionVersion(1, 1))
        assertEquals(2, CameraVendorOfficialGalleryStartupPolicy.selectFunctionVersion(2, 2))
        assertEquals(3, CameraVendorOfficialGalleryStartupPolicy.selectFunctionVersion(3, 3))
    }

    @Test
    fun selectedFunctionVersionRejectsConflictZeroAndVersionAboveAppLimit() {
        listOf(
            1 to 2,
            0 to 0,
            4 to 4,
        ).forEach { (first, second) ->
            val failure = runCatching {
                CameraVendorOfficialGalleryStartupPolicy.selectFunctionVersion(first, second)
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
    }

    @Test
    fun initialGallerySearchRequestsEveryStillAndMovieFormat() {
        assertEquals(
            CameraVendorSearchMode.ALL_FORMATS,
            CameraVendorOfficialGalleryStartupPolicy.initialObjectFormatMask(),
        )
    }

    @Test
    fun formatHintStartupPassIncludesJpgAndExtendedStillFormats() {
        assertEquals(
            listOf(
                CameraVendorSearchMode.FORMAT_JPEG,
                CameraVendorSearchMode.FORMAT_HEIF,
                CameraVendorSearchMode.FORMAT_RAW,
            ),
            CameraVendorOfficialGalleryStartupPolicy.formatHintMasks(),
        )
    }

    @Test
    fun blockingGalleryStartupDoesNotReadCurrentObjectHandleSnapshot() {
        assertFalse(CameraVendorOfficialGalleryStartupPolicy.shouldReadCurrentObjectHandleSnapshotDuringBlockingStartup())
    }
}
