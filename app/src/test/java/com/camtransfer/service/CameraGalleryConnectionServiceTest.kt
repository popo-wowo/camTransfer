package com.camtransfer.service

import com.camtransfer.service.connection.ActivateCameraWifiStep
import com.camtransfer.service.connection.CameraGalleryConnectionService
import com.camtransfer.service.connection.ConfirmGalleryModeStep
import com.camtransfer.service.connection.ConnectPtpStep
import com.camtransfer.service.connection.JoinCameraWifiStep
import com.camtransfer.service.connection.LoadGalleryStep
import com.camtransfer.service.connection.ReconnectPairedBleStep
import com.camtransfer.service.connection.TransferAuthorizationStep
import com.camtransfer.service.connection.WaitCameraWifiReadyStep
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraGalleryConnectionServiceTest {
    @Test
    fun coordinatorPublishesTransportReadyBeforeCatalogLoad() {
        val source = sourceFile(
            "service/connection/CameraGalleryConnectionCoordinator.kt",
        ).readText()
        val openMethod = source.substring(
            source.indexOf("suspend fun openMediaSession"),
            source.indexOf("suspend fun connectToGallery"),
        )
        val galleryMethod = source.substring(
            source.indexOf("suspend fun connectToGallery"),
            source.indexOf("private suspend fun joinCameraWifi"),
        )

        assertTrue(openMethod.contains("connectTransport("))
        assertFalse(openMethod.contains("loadCameraVendorGalleryObjectHandles"))
        assertTrue(galleryMethod.contains("openMediaSession(onStatus, onStep)"))
        assertTrue(galleryMethod.contains("loadGallery("))
    }

    @Test
    fun transportReadyStopsBeforeCatalogLoad() = runBlocking {
        val executed = mutableListOf<String>()
        val service = CameraGalleryConnectionService()

        service.connectTransport(
            reconnectPairedBle = ReconnectPairedBleStep { executed += "ble" },
            transferAuthorization = TransferAuthorizationStep { executed += "auth" },
            activateCameraWifi = ActivateCameraWifiStep { executed += "activate" },
            waitCameraWifiReady = WaitCameraWifiReadyStep { executed += "ready" },
            joinCameraWifi = JoinCameraWifiStep { executed += "wifi" },
            connectPtp = ConnectPtpStep { executed += "ptp" },
            confirmGalleryMode = ConfirmGalleryModeStep { executed += "mode" },
        )

        assertEquals(
            listOf("ble", "auth", "activate", "ready", "wifi", "ptp", "mode"),
            executed,
        )
    }

    @Test
    fun connectionServiceRunsIndependentStepsInOfficialOrder() = runBlocking {
        val started = mutableListOf<CameraConnectionStep>()
        val confirmed = mutableListOf<CameraConnectionStep>()
        val stepElapsed = mutableListOf<Long>()
        val executed = mutableListOf<String>()
        val service = CameraGalleryConnectionService(
            onStepStarted = started::add,
            onStepConfirmed = { step, elapsedMs ->
                confirmed += step
                stepElapsed += elapsedMs
            },
        )

        service.connect(
            reconnectPairedBle = ReconnectPairedBleStep { executed += "ble" },
            transferAuthorization = TransferAuthorizationStep { executed += "auth" },
            activateCameraWifi = ActivateCameraWifiStep { executed += "activate" },
            waitCameraWifiReady = WaitCameraWifiReadyStep { executed += "ready" },
            joinCameraWifi = JoinCameraWifiStep { executed += "wifi" },
            connectPtp = ConnectPtpStep { executed += "ptp" },
            confirmGalleryMode = ConfirmGalleryModeStep { executed += "mode" },
            loadGallery = LoadGalleryStep { executed += "load" },
        )

        assertEquals(CameraVendorOfficialGalleryConnectionPolicy.RequiredSteps, started)
        assertEquals(CameraVendorOfficialGalleryConnectionPolicy.RequiredSteps, confirmed)
        assertEquals(CameraVendorOfficialGalleryConnectionPolicy.RequiredSteps.size, stepElapsed.size)
        assert(stepElapsed.all { it >= 0L })
        assertEquals(
            listOf("ble", "auth", "activate", "ready", "wifi", "ptp", "mode", "load"),
            executed,
        )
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
}
