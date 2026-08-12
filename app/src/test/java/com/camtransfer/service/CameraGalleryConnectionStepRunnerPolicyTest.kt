package com.camtransfer.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class CameraGalleryConnectionStepRunnerPolicyTest {
    @Test
    fun legacyStepRunnerTypesAreDeleted() {
        listOf(
            "CameraGalleryConnectionCoordinator.kt",
            "CameraGalleryConnectionService.kt",
            "CameraGalleryConnectionStepRunner.kt",
            "CameraGalleryConnectionSteps.kt",
        ).forEach { name ->
            assertFalse(File("src/main/java/com/camtransfer/service/connection/$name").exists())
        }
    }
}
