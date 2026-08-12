package com.camtransfer.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class CameraGalleryConnectionServiceTest {
    @Test
    fun legacyGalleryConnectionPipelineIsNotRunnableInProduction() {
        listOf(
            "service/connection/CameraGalleryConnectionCoordinator.kt",
            "service/connection/CameraGalleryConnectionService.kt",
            "service/connection/CameraGalleryConnectionStepRunner.kt",
            "service/connection/CameraGalleryConnectionSteps.kt",
        ).forEach { path -> assertFalse("legacy connection pipeline remains: $path", sourceFileOrMissing(path).exists()) }
    }
    private fun sourceFileOrMissing(path: String): File = listOf(
        File("src/main/java/com/camtransfer/$path"),
        File("app/src/main/java/com/camtransfer/$path"),
    ).firstOrNull(File::exists) ?: File("src/main/java/com/camtransfer/$path")
}
