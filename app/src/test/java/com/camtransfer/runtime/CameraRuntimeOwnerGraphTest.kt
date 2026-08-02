package com.camtransfer.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeOwnerGraphTest {

    @Test
    fun productionHasOneRuntimeServiceAndNoLegacyOwners() {
        val manifest = source("src/main/AndroidManifest.xml")
        assertEquals(1, Regex("CameraRuntimeService").findAll(manifest).count())
        assertFalse(manifest.contains("CameraSessionKeepAliveService"))

        val main = source("src/main/java/com/camtransfer/MainActivity.kt")
        listOf(
            "ConnectionViewModel",
            "TransferViewModel",
            "CameraService(",
            "WiredCameraService(",
            "CameraFileSource",
            "prepareGalleryLoadingForTransfer",
        ).forEach { forbidden -> assertFalse("MainActivity contains $forbidden", main.contains(forbidden)) }

        assertFalse(File("src/main/java/com/camtransfer/viewmodel/ConnectionViewModel.kt").exists())
        assertFalse(File("src/main/java/com/camtransfer/viewmodel/TransferViewModel.kt").exists())
        assertFalse(File("src/main/java/com/camtransfer/service/TransferService.kt").exists())
        assertFalse(File("src/main/java/com/camtransfer/service/CameraSessionKeepAliveService.kt").exists())
        assertTrue(File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").exists())
    }

    @Test
    fun uiAndViewModelsDoNotImportPhysicalCameraApis() {
        val roots = listOf(
            File("src/main/java/com/camtransfer/ui"),
            File("src/main/java/com/camtransfer/viewmodel"),
        )
        val forbidden = listOf(
            "com.camtransfer.protocol.PtpConnection",
            "com.camtransfer.protocol.PtpCommands",
            "com.camtransfer.service.CameraFileSource",
            "com.camtransfer.service.CameraService",
            "com.camtransfer.service.WiredCameraService",
        )
        roots.flatMap { root -> root.walkTopDown().filter { it.extension == "kt" }.toList() }
            .forEach { file ->
                val text = file.readText()
                forbidden.forEach { api ->
                    assertFalse("${file.path} imports $api", text.contains("import $api"))
                }
            }
    }

    private fun source(path: String): String = File(path).readText()
}
