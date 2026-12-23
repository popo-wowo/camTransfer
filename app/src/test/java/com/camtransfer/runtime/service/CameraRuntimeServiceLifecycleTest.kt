package com.camtransfer.runtime.service

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
        assertTrue(creation.contains("ConfiguredDownloadSinkFactory(applicationContext, folderSettingsStore, telemetry)"))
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
        assertFalse(destroy.contains("runBlocking"))
        assertTrue(destroy.indexOf("releaseLocks()") < destroy.indexOf("processOwner.releaseAfter"))
        assertTrue(destroy.indexOf("runtime.requestConnectionCancellation()") < destroy.indexOf("processOwner.releaseAfter"))
        assertTrue(destroy.indexOf("runtimeJob.join()") < destroy.indexOf("database.close()"))
        assertFalse(destroy.contains("CameraRuntimeServiceDisconnect.execute"))
        assertFalse(destroy.contains("CameraRuntimeCommand.CancelDownload"))
        assertTrue(source.indexOf("processOwner.tryAcquire()") < source.indexOf("CameraRuntimeDatabaseFactory.open("))
        assertTrue(source.contains("if (!ownsRuntime || destroying) return null"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun newServiceCannotAcquireTheDatabaseOrCameraWhileOldOwnerDrains() = runTest {
        val owner = CameraRuntimeServiceOwner(this)
        val blocked = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        assertTrue(owner.tryAcquire())
        owner.releaseAfter {
            events += "draining"
            blocked.await()
            events += "database closed"
        }
        assertFalse(owner.tryAcquire())
        runCurrent()
        assertTrue(events == listOf("draining"))
        assertFalse(owner.tryAcquire())
        blocked.complete(Unit)
        runCurrent()
        assertTrue(events == listOf("draining", "database closed"))
        assertTrue(owner.tryAcquire())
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
