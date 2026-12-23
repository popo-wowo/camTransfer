package com.camtransfer.runtime.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeServiceLifecycleTest {
    @Test
    fun failureToAcquireTheSecondLockReleasesTheFirst() {
        val events = mutableListOf<String>()
        assertFalse(CameraRuntimeServiceCleanup.acquireSessionLocks(
            acquireWifi = { events += "wifi" },
            acquireWake = { events += "wake"; throw SecurityException("permission revoked") },
            releaseLocks = { events += "release" },
        ))
        assertTrue(events == listOf("wifi", "wake", "release"))
        events.clear()
        assertFalse(CameraRuntimeServiceCleanup.acquireSessionLocks(
            acquireWifi = { throw IllegalStateException("wifi unavailable") },
            acquireWake = { events += "wake" },
            releaseLocks = { events += "release" },
        ))
        assertTrue(events == listOf("release"))
    }

    @Test
    fun productionCompositionInjectsOneTelemetrySinkIntoEveryTerminalOwner() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt").readText()
        val creation = source.substringAfter("override fun onCreate()").substringBefore("override fun onBind")

        assertTrue(creation.contains("val telemetry = DiagnosticCameraRuntimeTelemetrySink(applicationContext)"))
        assertTrue(creation.contains("VendorWifiCameraSessionFactory.production("))
        assertTrue(creation.contains("telemetry = telemetry"))
        assertTrue(creation.contains("telemetryContextProvider = ::runtimeTelemetryContextFor"))
        assertTrue(creation.contains("MediaStoreDownloadSink(applicationContext, telemetry)"))
        assertTrue(creation.contains("DefaultCameraSessionRuntime("))
    }

    @Test
    fun serviceCreationDoesNotBlockOrRestorePhysicalSessionState() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt").readText()

        assertFalse(source.substringAfter("override fun onCreate()")
            .substringBefore("override fun onBind").contains("runBlocking"))
        assertFalse(source.contains("reconcileLocal(it.batchID"))
        assertFalse(source.contains("START_STICKY"))
        assertTrue(source.contains("START_NOT_STICKY"))
    }

    @Test
    fun destroyPersistsSystemStopBeforeBestEffortCleanupAndNeverSendsUserCancel() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt").readText()
        val destroy = source.substringAfter("override fun onDestroy()")
            .substringBefore("private fun applySnapshot")

        assertTrue(destroy.contains("runtime.prepareForServiceDestruction"))
        assertTrue(destroy.indexOf("runtime.prepareForServiceDestruction") < destroy.indexOf("runtime.close()"))
        assertTrue(destroy.contains("finally"))
        assertTrue(destroy.contains("CameraRuntimeServiceCleanup.execute"))
        assertFalse(destroy.contains("CameraRuntimeServiceDisconnect.execute"))
        assertFalse(destroy.contains("CameraRuntimeCommand.CancelDownload"))
    }

    @Test
    fun destructionCleanupContinuesAfterRuntimeAndLockFailures() {
        val events = mutableListOf<String>()

        CameraRuntimeServiceCleanup.execute(
            closeRuntime = {
                events += "runtime"
                error("runtime close failed")
            },
            releaseLocks = {
                events += "locks"
                error("lock release failed")
            },
            closeDatabase = { events += "database" },
        )

        assertTrue(events == listOf("runtime", "locks", "database"))
    }

    @Test
    fun manifestKeepsOnlyConnectedDeviceForegroundTypeAndNoWorkManagerRecovery() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val gradle = File("../build.gradle.kts").readText() + File("build.gradle.kts").readText()

        assertTrue(manifest.contains("foregroundServiceType=\"connectedDevice\""))
        assertFalse(manifest.contains("dataSync"))
        assertFalse(gradle.contains("androidx.work"))
    }
}
