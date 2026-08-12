package com.camtransfer.service

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun connectionAdapterReportsPerStepElapsedTime() = runBlocking {
        val confirmed = mutableListOf<Pair<CameraConnectionStep, Long>>()
        val clockTicks = ArrayDeque(listOf(100L, 175L))
        val adapter = CameraVendorOfficialGalleryConnectionAdapter(
            onStepConfirmed = { step, elapsedMs -> confirmed += step to elapsedMs },
            elapsedRealtimeMs = { clockTicks.removeFirst() },
        )

        adapter.confirmStep(CameraConnectionStep.ReconnectPairedBle) { "ble" }

        assertEquals(listOf(CameraConnectionStep.ReconnectPairedBle to 75L), confirmed)
    }

    private fun sourceFile(path: String): File = listOf(
        File("src/main/java/com/camtransfer/$path"),
        File("app/src/main/java/com/camtransfer/$path"),
    ).first(File::exists)

    private fun sourceFileOrMissing(path: String): File = listOf(
        File("src/main/java/com/camtransfer/$path"),
        File("app/src/main/java/com/camtransfer/$path"),
    ).firstOrNull(File::exists) ?: File("src/main/java/com/camtransfer/$path")
}
