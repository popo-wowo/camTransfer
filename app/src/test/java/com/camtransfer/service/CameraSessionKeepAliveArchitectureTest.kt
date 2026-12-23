package com.camtransfer.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSessionKeepAliveArchitectureTest {
    @Test
    fun manifestDeclaresRuntimeForegroundServiceAndLockSupport() {
        val manifest = File("src/main/AndroidManifest.xml").readText()

        assertTrue(manifest.contains("android.permission.WAKE_LOCK"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"))
        assertTrue(manifest.contains("android.permission.POST_NOTIFICATIONS"))
        assertTrue(manifest.contains(".runtime.service.CameraRuntimeService"))
        assertTrue(manifest.contains("android:foregroundServiceType=\"connectedDevice\""))
        assertFalse(manifest.contains("CameraSessionKeepAliveService"))
    }

    @Test
    fun runtimeServiceIsTheOnlyLifecycleAndLockOwner() {
        val source = sourceFile("runtime/service/CameraRuntimeService.kt").readText()

        assertTrue(source.contains("class CameraRuntimeService : LifecycleService()"))
        assertTrue(source.contains("DefaultCameraSessionRuntime("))
        assertTrue(source.contains("runtime.snapshot.collectLatest(::applySnapshot)"))
        assertTrue(source.contains("CameraRuntimeServicePolicy.decide"))
        assertTrue(source.contains("acquireLocks()"))
        assertTrue(source.contains("releaseLocks()"))
        assertTrue(source.contains("return START_NOT_STICKY"))
        assertFalse(source.contains("connectPairedCameraToGallery"))
        assertFalse(source.contains("loadCameraVendorGalleryObjectHandles"))
    }

    @Test
    fun runtimeClientHidesServiceAndPhysicalObjectsFromPresentation() {
        val source = sourceFile("runtime/service/CameraRuntimeClient.kt").readText()

        assertTrue(source.contains("val snapshot: StateFlow<CameraRuntimeSnapshot>"))
        assertTrue(source.contains("suspend fun send("))
        assertFalse(source.contains("PtpConnection"))
        assertFalse(source.contains("PtpCommands"))
        assertFalse(source.contains("CameraFileSource"))
        assertFalse(source.contains("WifiNetworkSpecifier"))
    }

    @Test
    fun runtimeViewModelUsesClientInsteadOfLegacyConnectionOwner() {
        val source = sourceFile("viewmodel/CameraRuntimeViewModel.kt").readText()

        assertTrue(source.contains("private val client = CameraRuntimeClient(app)"))
        assertTrue(source.contains("client.send("))
        assertFalse(source.contains("CameraService("))
        assertFalse(source.contains("TransferService("))
        assertFalse(source.contains("CameraFileSource"))
        assertFalse(source.contains("PtpConnection"))
    }

    @Test
    fun runtimeDisconnectOwnsCatalogAndPhysicalTeardownOrdering() {
        val source = sourceFile("runtime/DefaultCameraSessionRuntime.kt").readText()
        val method = source.substring(
            source.indexOf("private suspend fun disconnect"),
            source.indexOf("private suspend fun discardRecovery"),
        )

        assertTrue(method.indexOf("publish(CameraRuntimeEvent.Disconnecting") < method.indexOf("mutation.disconnect"))
        assertTrue(method.indexOf("catalogRuntime.clearSession") < method.indexOf("mutation.disconnect"))
        assertTrue(method.indexOf("mutation.disconnect") < method.indexOf("CameraRuntimeEvent.Disconnected"))
    }

    @Test
    fun legacyLifecycleOwnersAreDeleted() {
        assertFalse(sourceFileOrMissing("service/CameraSessionKeepAliveService.kt").exists())
        assertFalse(sourceFileOrMissing("viewmodel/ConnectionViewModel.kt").exists())
        assertFalse(sourceFileOrMissing("viewmodel/TransferViewModel.kt").exists())
        assertFalse(sourceFileOrMissing("service/TransferService.kt").exists())
    }

    private fun sourceFile(path: String): File =
        listOf(
            File("src/main/java/com/camtransfer/$path"),
            File("app/src/main/java/com/camtransfer/$path"),
        ).first { it.exists() }

    private fun sourceFileOrMissing(path: String): File =
        listOf(
            File("src/main/java/com/camtransfer/$path"),
            File("app/src/main/java/com/camtransfer/$path"),
        ).firstOrNull { it.exists() } ?: File("src/main/java/com/camtransfer/$path")
}
