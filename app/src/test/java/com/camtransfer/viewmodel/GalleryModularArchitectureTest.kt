package com.camtransfer.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GalleryModularArchitectureTest {
    @Test
    fun galleryRuntimeOwnsPhysicalPipelinesWhilePresentationControllersRemainSplit() {
        val presentationFiles = listOf(
            "viewmodel/gallery/GalleryBrowseModeController.kt",
            "viewmodel/gallery/GalleryRequestScheduler.kt",
            "viewmodel/gallery/GallerySelectionController.kt",
            "viewmodel/gallery/HighDefinitionPreviewSession.kt",
            "gallery/CameraGallerySession.kt",
            "catalog/CameraCatalogRuntime.kt",
        )

        presentationFiles.forEach { path ->
            assertTrue("Missing terminal gallery file: $path", sourceFile(path).exists())
        }
        assertFalse(sourceFile("viewmodel/gallery/GalleryFilesController.kt").exists())
        assertFalse(sourceFile("viewmodel/gallery/GalleryThumbnailController.kt").exists())
        assertFalse(sourceFile("viewmodel/gallery/GalleryPreviewController.kt").exists())
    }

    @Test
    fun browseViewModelIsPresentationOnlyAndBindsRuntimeGallerySession() {
        val source = sourceFile("viewmodel/BrowseViewModel.kt").readText()

        assertTrue(source.contains("CameraGallerySession"))
        assertTrue(source.contains("fun attach(session: CameraGallerySession?)"))
        assertTrue(source.contains("GalleryBrowseModeController"))
        assertTrue(source.contains("GallerySelectionController"))
        assertTrue(source.contains("HighDefinitionPreviewSessionPolicy"))
        assertFalse(source.contains("CameraFileSource"))
        assertFalse(source.contains("PtpConnection"))
        assertFalse(source.contains("CameraService"))
        assertFalse(source.contains("class ThumbnailLoadQueue"))
    }

    @Test
    fun galleryUiDoesNotImportCameraProtocolOrConnectionModules() {
        val uiRoot = listOf(
            File("src/main/java/com/camtransfer/ui"),
            File("app/src/main/java/com/camtransfer/ui"),
        ).first { it.exists() }
        val uiFiles = uiRoot
            .walkTopDown()
            .filter { it.isFile && it.name.startsWith("Gallery") && it.extension == "kt" }
            .toList()

        assertTrue("Expected split Gallery UI files", uiFiles.size >= 5)
        uiFiles.forEach { file ->
            val source = file.readText()
            assertFalse("${file.name} imports PTP commands", source.contains("com.camtransfer.protocol.PtpCommands"))
            assertFalse("${file.name} imports PTP connection", source.contains("com.camtransfer.protocol.PtpConnection"))
            assertFalse("${file.name} imports BLE", source.contains("com.camtransfer.ble"))
            assertFalse("${file.name} imports Wi-Fi", source.contains("com.camtransfer.wifi"))
            assertFalse("${file.name} imports connection module", source.contains("com.camtransfer.service.connection"))
        }
    }

    private fun sourceFile(path: String): File =
        listOf(
            File("src/main/java/com/camtransfer/$path"),
            File("app/src/main/java/com/camtransfer/$path"),
        ).firstOrNull { it.exists() } ?: File("app/src/main/java/com/camtransfer/$path")
}
