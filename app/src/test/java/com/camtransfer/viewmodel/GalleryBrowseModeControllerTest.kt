package com.camtransfer.viewmodel

import com.camtransfer.model.CameraFile
import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.model.ObjectInfo
import com.camtransfer.protocol.PtpObjectFormat
import com.camtransfer.viewmodel.gallery.GalleryBrowseMode
import com.camtransfer.viewmodel.gallery.GalleryBrowseModeController
import com.camtransfer.viewmodel.gallery.HighDefinitionPreviewSessionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GalleryBrowseModeControllerTest {
    @Test
    fun defaultsToThumbnailModeAndTodayDate() {
        val controller = GalleryBrowseModeController(todayProvider = { LocalDate.of(2026, 7, 3) })

        assertEquals(GalleryBrowseMode.THUMBNAIL, controller.state.value.mode)
        assertEquals(LocalDate.of(2026, 7, 3), controller.state.value.highDefinitionDate)
    }

    @Test
    fun switchingModeDoesNotResetSelectedHighDefinitionDate() {
        val controller = GalleryBrowseModeController(todayProvider = { LocalDate.of(2026, 7, 3) })

        controller.setHighDefinitionDate(LocalDate.of(2026, 7, 1))
        controller.setMode(GalleryBrowseMode.HD_PREVIEW)
        controller.setMode(GalleryBrowseMode.THUMBNAIL)

        assertEquals(LocalDate.of(2026, 7, 1), controller.state.value.highDefinitionDate)
    }

    @Test
    fun previewSessionPolicyKeepsOnlyDisplayFilesForActiveDate() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = listOf(
            cameraFile(handle = 1, filename = "DSCF0001.JPG", captureDate = "20260703T101010"),
            cameraFile(handle = 2, filename = "DSCF0002.HEIF", captureDate = "20260703T111010", format = PtpObjectFormat.HEIF),
            cameraFile(handle = 3, filename = "DSCF0003.RAF", captureDate = "20260703T121010", format = PtpObjectFormat.CAMERA_VENDOR_RAF),
            cameraFile(handle = 4, filename = "DSCF0004.JPG", captureDate = "20260702T101010"),
            cameraFile(handle = 5, filename = "DSCF0005.MOV", captureDate = "20260703T131010", format = PtpObjectFormat.MOV),
        )

        val previewFiles = HighDefinitionPreviewSessionPolicy.previewableFilesForDate(files, activeDate)

        assertEquals(listOf(1, 2), previewFiles.map { it.info.handle })
    }

    @Test
    fun previewItemsKeepDisplayCandidatesIndependentInCatalogOrder() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = listOf(
            cameraFile(
                handle = 12,
                filename = "0x0000000C",
                captureDate = "20260703T101010",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 11,
                filename = "0x0000000B",
                captureDate = "20260703T101010",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(handle = 10, filename = "DSCF0010.JPG", captureDate = "20260703T101010"),
        )

        val items = HighDefinitionPreviewSessionPolicy.previewItemsForDate(files, activeDate)

        assertEquals(listOf(12, 11, 10), items.map { it.previewFile.info.handle })
        assertEquals(
            listOf(
                setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
                setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
                emptySet(),
            ),
            items.map { it.previewFile.formatHints },
        )
    }

    @Test
    fun preferredActiveDateFallsBackToLatestPreviewableCameraDate() {
        val currentDate = LocalDate.of(2026, 7, 4)
        val files = listOf(
            cameraFile(handle = 1, filename = "DSCF0001.JPG", captureDate = "20260702T101010"),
            cameraFile(handle = 2, filename = "DSCF0002.HEIF", captureDate = "20260703T101010", format = PtpObjectFormat.HEIF),
            cameraFile(handle = 3, filename = "DSCF0003.RAF", captureDate = "20260703T111010", format = PtpObjectFormat.CAMERA_VENDOR_RAF),
        )

        val preferred = HighDefinitionPreviewSessionPolicy.preferredActiveDate(files, currentDate)

        assertEquals(LocalDate.of(2026, 7, 3), preferred)
    }

    @Test
    fun previewItemsKeepAllAmbiguousPlaceholdersWithoutWaitingForThumbnailMetadata() {
        val activeDate = LocalDate.of(2026, 6, 28)
        val files = (1..580).map { handle ->
            cameraFile(
                handle = handle,
                filename = "0x%08X".format(handle),
                captureDate = "20260628",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            )
        }

        val items = HighDefinitionPreviewSessionPolicy.previewItemsForDate(files, activeDate)

        assertEquals(580, items.size)
        assertEquals((1..580).toList(), items.map { it.previewFile.info.handle })
    }

    @Test
    fun adjacentAmbiguousPlaceholdersRemainIndependentPreviewCandidates() {
        val activeDate = LocalDate.of(2026, 6, 28)
        val files = listOf(
            cameraFile(
                handle = 1806,
                filename = "0x0000070E",
                captureDate = "20260628",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 1805,
                filename = "0x0000070D",
                captureDate = "20260628",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
        )

        val items = HighDefinitionPreviewSessionPolicy.previewItemsForDate(files, activeDate)

        assertEquals(listOf(1806, 1805), items.map { it.previewFile.info.handle })
        assertTrue(items.all { it.previewFile.formatHints == setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE) })
    }

    @Test
    fun resolvedRawAndVideoKindsOverrideExtendedStillHints() {
        val activeDate = LocalDate.of(2026, 6, 28)
        val files = listOf(
            cameraFile(
                handle = 1,
                filename = "DSCF0001.RAF",
                captureDate = "20260628",
                format = PtpObjectFormat.CAMERA_VENDOR_RAF,
                formatHints = setOf(CameraFileFormatHint.RAW, CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 2,
                filename = "DSCF0002.RAW",
                captureDate = "20260628",
                format = PtpObjectFormat.CAMERA_VENDOR_RAF_ALT,
                formatHints = setOf(CameraFileFormatHint.HEIF, CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 3,
                filename = "DSCF0003.MOV",
                captureDate = "20260628",
                format = PtpObjectFormat.MOV,
                formatHints = setOf(CameraFileFormatHint.VIDEO, CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 4,
                filename = "0x00000004",
                captureDate = "20260628",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
        )

        val items = HighDefinitionPreviewSessionPolicy.previewItemsForDate(files, activeDate)

        assertEquals(listOf(4), items.map { it.previewFile.info.handle })
    }

    @Test
    fun availableDatesComeFromPlaceholdersBeforeFormatsAreResolved() {
        val files = listOf(
            cameraFile(
                handle = 1,
                filename = "0x00000001",
                captureDate = "20260628",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
            cameraFile(
                handle = 2,
                filename = "0x00000002",
                captureDate = "20260620",
                format = PtpObjectFormat.UNDEFINED,
                formatHints = setOf(CameraFileFormatHint.EXTENDED_STILL_CANDIDATE),
            ),
        )

        val dates = HighDefinitionPreviewSessionPolicy.availableDates(files)

        assertEquals(
            listOf(LocalDate.of(2026, 6, 28), LocalDate.of(2026, 6, 20)),
            dates,
        )
    }

    @Test
    fun previewSessionPrioritizesCurrentVisibleUnloadedHandle() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = (1..6).map { handle ->
            cameraFile(
                handle = handle,
                filename = "DSCF%04d.JPG".format(handle),
                captureDate = "20260703T101010",
            )
        }
        val session = HighDefinitionPreviewSessionPolicy.build(files, activeDate)
            .prioritizeVisibleHandles(
                visibleHandles = listOf(5, 6),
                loadedHandles = setOf(1, 2),
                loadingHandles = setOf(3),
            )

        assertEquals(5, session.nextFile(loadedHandles = setOf(1, 2), loadingHandles = setOf(3))?.info?.handle)
    }

    @Test
    fun completingEarlierReadDoesNotOverrideVisiblePriority() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = (1..6).map { handle ->
            cameraFile(
                handle = handle,
                filename = "DSCF%04d.JPG".format(handle),
                captureDate = "20260703T101010",
            )
        }
        val session = HighDefinitionPreviewSessionPolicy.build(files, activeDate)
            .prioritizeVisibleHandles(
                visibleHandles = listOf(5, 6),
                loadedHandles = emptySet(),
                loadingHandles = setOf(1),
            )
            .markLoaded(1)

        assertEquals(5, session.nextFile(loadedHandles = setOf(1), loadingHandles = emptySet())?.info?.handle)
    }

    @Test
    fun completingLowerScreenReadDoesNotOverrideUpwardVisiblePriority() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = (8 downTo 1).map { handle ->
            cameraFile(
                handle = handle,
                filename = "DSCF%04d.JPG".format(handle),
                captureDate = "20260703T101010",
            )
        }
        val session = HighDefinitionPreviewSessionPolicy.build(files, activeDate)
            .prioritizeVisibleHandles(
                visibleHandles = listOf(7, 6),
                loadedHandles = emptySet(),
                loadingHandles = setOf(3),
            )
            .markLoaded(3)

        assertEquals(7, session.nextFile(loadedHandles = setOf(3), loadingHandles = emptySet())?.info?.handle)
    }

    @Test
    fun previewSessionLoadsOnlyVisibleWindowBeforeFallingIdle() {
        val activeDate = LocalDate.of(2026, 7, 3)
        val files = (1..40).map { handle ->
            cameraFile(
                handle = handle,
                filename = "DSCF%04d.JPG".format(handle),
                captureDate = "20260703T101010",
            )
        }
        val session = HighDefinitionPreviewSessionPolicy.build(files, activeDate)
            .prioritizeVisibleHandles(
                visibleHandles = listOf(10, 11),
                loadedHandles = emptySet(),
                loadingHandles = emptySet(),
            )
        val loadedWindow = (5..31).toSet()

        assertEquals(10, session.nextFile(loadedHandles = emptySet(), loadingHandles = emptySet())?.info?.handle)
        assertEquals(null, session.nextFile(loadedHandles = loadedWindow, loadingHandles = emptySet()))
    }

    @Test
    fun availableDatesAreUniqueAndDescending() {
        val files = listOf(
            cameraFile(handle = 1, filename = "DSCF0001.JPG", captureDate = "20260701T101010"),
            cameraFile(handle = 2, filename = "DSCF0002.JPG", captureDate = "20260703T101010"),
            cameraFile(handle = 3, filename = "DSCF0003.JPG", captureDate = "20260703T121010"),
            cameraFile(handle = 4, filename = "DSCF0004.JPG", captureDate = "20260702T101010"),
        )

        val availableDates = HighDefinitionPreviewSessionPolicy.availableDates(files)

        assertEquals(
            listOf(
                LocalDate.of(2026, 7, 3),
                LocalDate.of(2026, 7, 2),
                LocalDate.of(2026, 7, 1),
            ),
            availableDates,
        )
        assertTrue(availableDates.distinct().size == availableDates.size)
    }

    private fun cameraFile(
        handle: Int,
        filename: String,
        captureDate: String,
        format: Int = PtpObjectFormat.JPEG,
        formatHints: Set<CameraFileFormatHint> = emptySet(),
    ): CameraFile =
        CameraFile(
            info = ObjectInfo(
                handle = handle,
                storageId = 1,
                format = format,
                compressedSize = 1_000_000,
                thumbFormat = PtpObjectFormat.JPEG,
                thumbCompressedSize = 24_000,
                thumbPixWidth = 320,
                thumbPixHeight = 240,
                imagePixWidth = 6000,
                imagePixHeight = 4000,
                parentObject = 0,
                filename = filename,
                captureDate = captureDate,
            ),
            formatHints = formatHints,
        )
}
