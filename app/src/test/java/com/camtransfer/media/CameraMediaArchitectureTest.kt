package com.camtransfer.media

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMediaArchitectureTest {
    @Test
    fun onlySchedulerReferencesPrivateMediaLane() {
        val mediaRoot = sourceFile("media")
        val references = mediaRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                file.readText().contains("CameraMediaCommandLane") &&
                    file.name != "CameraMediaCommandLane.kt"
            }
            .map { it.name }
            .toList()

        assertEqualsOne("CameraMediaScheduler.kt", references)
    }

    @Test
    fun scopedGatewaysDoNotExposeTransportOrLane() {
        val gatewaySource = sourceFile("media/CameraMediaGateways.kt").readText()

        assertFalse(gatewaySource.contains("CameraTransportOperations"))
        assertFalse(gatewaySource.contains("CameraMediaCommandLane"))
        assertFalse(gatewaySource.contains("CameraCommandContext"))
        assertTrue(gatewaySource.contains("interface CatalogMediaGateway"))
        assertTrue(gatewaySource.contains("interface GalleryMediaGateway"))
        assertTrue(gatewaySource.contains("interface DownloadMediaGateway"))
    }

    @Test
    fun uiAndViewModelsCannotImportPhysicalMediaInternals() {
        val roots = listOf(sourceFile("ui"), sourceFile("viewmodel"))
        val forbidden = listOf(
            "com.camtransfer.media.CameraTransportOperations",
            "com.camtransfer.media.internal.CameraMediaCommandLane",
            "com.camtransfer.protocol.PtpConnection",
            "com.camtransfer.protocol.PtpCommands",
        )

        roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }.forEach { file ->
            val source = file.readText()
            forbidden.forEach { import ->
                assertFalse("${file.name} imports $import", source.contains("import $import"))
            }
        }
    }

    @Test
    fun galleryDisplayUiDoesNotDecodeCameraBytesOrOwnDecodedLru() {
        val displayFiles = listOf(
            sourceFile("ui/BrowseScreen.kt"),
            sourceFile("ui/GalleryGrid.kt"),
            sourceFile("ui/GalleryGridItem.kt"),
            sourceFile("ui/HighDefinitionPreviewScreen.kt"),
            sourceFile("ui/GalleryPreviewDialog.kt"),
        )

        displayFiles.forEach { file ->
            val source = file.readText()
            assertFalse("${file.name} decodes encoded camera bytes", source.contains("decodeThumbnailBitmap"))
            assertFalse("${file.name} owns a decoded LRU", source.contains("GalleryDecodedThumbnailCache"))
        }
    }

    @Test
    fun gallerySessionDoesNotExposeDirectMediaReadBypasses() {
        val source = sourceFile("gallery/CameraGallerySession.kt").readText()

        assertFalse(source.contains("fun loadThumbnail("))
        assertFalse(source.contains("fun loadHighDefinitionPreview("))
        assertFalse(source.contains("fun loadExplicitPreview("))
        assertFalse(source.contains("highDefinitionPreviews"))
    }

    private fun assertEqualsOne(expected: String, actual: List<String>) {
        assertTrue("Expected only $expected but found $actual", actual == listOf(expected))
    }

    private fun sourceFile(path: String): File = listOf(
        File("src/main/java/com/camtransfer/$path"),
        File("app/src/main/java/com/camtransfer/$path"),
    ).firstOrNull(File::exists) ?: File("app/src/main/java/com/camtransfer/$path")
}
