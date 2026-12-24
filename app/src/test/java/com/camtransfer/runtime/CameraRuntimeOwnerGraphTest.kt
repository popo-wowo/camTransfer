package com.camtransfer.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeOwnerGraphTest {

    @Test
    fun onlyRuntimeCanStartTheVerifiedWifiCatalogAndNoHandleScanningRemains() {
        val main = File("src/main/java/com/camtransfer")
        val sources = main.walkTopDown().filter { it.extension == "kt" }.toList()
        val calls = sources.filter { it.readText().contains(".loadCameraVendorGalleryObjectHandles(") }
        assertEquals(listOf("VendorWifiMediaPort.kt"), calls.map { it.name })
        val wireless = listOf("protocol/PtpCommands.kt", "service/gallery/PtpCameraGallerySource.kt",
            "media/wifi/VendorWifiMediaPort.kt").joinToString { File(main, it).readText() }
        for (obsolete in listOf("hiddenHandleCandidates", "hiddenStillObjectInfos", "forwardObjectInfos",
            "galleryObjectInfos(", "GET_STORAGE_IDS", "GET_OBJECT_HANDLES", "fun listFiles(")) {
            assertFalse("obsolete Wi-Fi catalog path $obsolete", wireless.contains(obsolete))
        }
    }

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

    @Test
    fun runtimeServiceBuildsTheOnlyProductionConnectionGraph() {
        val runtimeService = source("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt")

        assertTrue(runtimeService.contains("VendorWifiCameraSessionFactory.production("))
        assertTrue(runtimeService.contains("SessionMutationCoordinator(sessionFactory)"))
        assertFalse(runtimeService.contains("runtimeSessionFactory()"))

        val factory = source("src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt")
        assertTrue(factory.contains("initialFacts = CameraCompatibilityFacts("))
        assertTrue(factory.contains("pairingAuthorization = primitives.pairingRecord(context.expectedCameraID)"))
        assertTrue(factory.contains("CameraCompatibilityEvidenceTier.BOOTSTRAP"))
        assertTrue(factory.contains("bootstrapOnly = true"))
        assertTrue(factory.contains("CameraVendorBleProfile.LEGACY_PAIR_SERVICE"))
        assertTrue(factory.contains("CameraVendorBleProfile.MODERN_PAIR_SERVICE"))
        listOf(
            "IMAGE_TRANSFER_SETTING_CHAR",
            "IMAGE_TRANSFER_SETTING_EX_CHAR",
            "IMAGE_RESIZE_SETTING_CHAR",
            "LAUNCH_REQUEST_CHAR",
            "AP_STATE_CHAR",
        ).forEach { characteristic ->
            assertTrue("production registry misses $characteristic", factory.contains(characteristic))
        }
        assertFalse(factory.contains("compatibilityFamily = CameraCompatibilityFamily.LEGACY"))
    }

    @Test
    fun physicalCameraAdaptersHaveOnlyTheRuntimeServiceProductionEntry() {
        val productionRoot = File("src/main/java/com/camtransfer")
        val sources = productionRoot.walkTopDown()
            .filter { it.extension == "kt" }
            .toList()
        val cameraServiceConsumers = sources
            .filter { it.path != "src/main/java/com/camtransfer/service/CameraService.kt" }
            .filter { Regex("\\bCameraService\\s*\\(").containsMatchIn(it.readText()) }
            .map { it.path.removePrefix("src/main/java/com/camtransfer/") }
        assertEquals(
            listOf("runtime/service/CameraRuntimeService.kt"),
            cameraServiceConsumers,
        )

        val galleryServiceConsumers = sources
            .filter { it.path != "src/main/java/com/camtransfer/service/GalleryService.kt" }
            .filter { Regex("\\bGalleryService\\s*\\(").containsMatchIn(it.readText()) }
        assertTrue("GalleryService must not have a production consumer", galleryServiceConsumers.isEmpty())

        val uiAndViewModelSources = listOf(
            File("src/main/java/com/camtransfer/ui"),
            File("src/main/java/com/camtransfer/viewmodel"),
        ).flatMap { root -> root.walkTopDown().filter { it.extension == "kt" }.toList() }
        uiAndViewModelSources.forEach { file ->
            assertFalse("${file.path} constructs CameraRuntimeService", file.readText().contains("CameraRuntimeService("))
            assertFalse("${file.path} constructs CameraService", file.readText().contains("CameraService("))
            assertFalse("${file.path} constructs GalleryService", file.readText().contains("GalleryService("))
        }
    }

    @Test
    fun pairingConfirmationHandsOffTheServiceOwnedBleHandshakeToRuntime() {
        val cameraService = source("src/main/java/com/camtransfer/service/CameraService.kt")
        val factory = source("src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt")
        assertTrue(cameraService.contains("runtimeHandshake"))
        assertTrue(cameraService.contains("runtimeHandshakeAgeMs"))
        assertTrue(factory.contains("VendorWifiRuntimeHandshakeLease"))
        assertTrue(cameraService.contains("handshake = null"))
        assertTrue(cameraService.contains("handshakeUpdatedAtMs = 0L"))
        assertFalse(
            cameraService.contains(
                "internal suspend fun confirmPairingForRuntime() {\n" +
                    "        confirmPairing()\n" +
                    "        val cameraID = requireNotNull(rememberedPairing()?.cameraId) {\n" +
                    "            \"paired camera identity was not persisted\"\n" +
                    "        }\n" +
                    "        handshake?.disconnect()",
            ),
        )
        assertTrue(factory.contains("val handshakeLease = primitives.handshakeLease(context.expectedCameraID)"))
        assertTrue(factory.contains("canReuseHandshake = { handshakeLease.reusable }"))
        assertTrue(cameraService.contains("CameraVendorBleSessionReusePolicy.canReuseForTransferActivation"))
    }

    @Test
    fun legacyConnectionOwnersAreDeletedAndCameraServiceIsFactsFacadeOnly() {
        listOf(
            "src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt",
            "src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionService.kt",
            "src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionStepRunner.kt",
            "src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionSteps.kt",
        ).forEach { path -> assertFalse("legacy production owner remains: $path", File(path).exists()) }

        val cameraService = source("src/main/java/com/camtransfer/service/CameraService.kt")
        listOf(
            "connectExistingCameraWifiToGallery",
            "connectPairedCameraToGallery",
            "retryCameraWifiToGallery",
            "loadCameraVendorGalleryObjectHandles",
            "connection.connect(",
            "CameraGalleryConnectionCoordinator",
        ).forEach { forbidden ->
            assertFalse("CameraService retains production bypass: $forbidden", cameraService.contains(forbidden))
        }
        assertTrue(cameraService.contains("productionConnectionPrimitives()"))
        assertFalse(cameraService.contains(": CameraFileSource"))
        assertFalse(cameraService.contains("override suspend fun listFiles"))
        assertFalse(cameraService.contains("fun getFileStream"))
    }

    @Test
    fun legacyStepLedgerAndLoadGalleryStepAreDeletedButRuntimeCatalogCommandRemains() {
        assertTrue(
            runCatching {
                Class.forName("com.camtransfer.service.CameraVendorOfficialGalleryConnectionPolicy")
            }.isFailure,
        )
        assertTrue(
            runCatching {
                Class.forName("com.camtransfer.service.CameraVendorOfficialGalleryConnectionAdapter")
            }.isFailure,
        )
        assertFalse(com.camtransfer.service.CameraConnectionStep.entries.any { it.name == "LoadGallery" })

        val command = CameraRuntimeCommand.LoadGallery("all-media")
        assertEquals("all-media", command.queryFingerprint)
    }

    @Test
    fun catalogStartupIsRuntimeOwnedAndAbsentFromConnectionGraph() {
        val runtime = source("src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt")
        val orchestrator = source("src/main/java/com/camtransfer/runtime/connection/CameraConnectionOrchestrator.kt")
        val factory = source("src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt")

        assertTrue(runtime.contains("is CameraRuntimeCommand.LoadGallery -> loadGallery(command)"))
        assertTrue(runtime.contains("catalogRuntime.query(catalogAccess.gateway"))
        assertFalse(orchestrator.contains("loadCameraVendorGalleryObjectHandles"))
        assertFalse(orchestrator.contains("catalogRuntime"))
        assertFalse(factory.contains("loadCameraVendorGalleryObjectHandles"))
    }

    @Test
    fun productionWifiLossIsInjectedIntoTheSingleRuntimeOwner() {
        val runtimeService = source("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt")
        val cameraService = source("src/main/java/com/camtransfer/service/CameraService.kt")

        assertTrue(runtimeService.contains("cameraService.setTransportLossListener(runtime::notifyTransportLost)"))
        assertTrue(cameraService.contains("wifiConnector.setTransportEventListener"))
        assertFalse(cameraService.contains("DefaultCameraSessionRuntime"))
    }

    private fun source(path: String): String = File(path).readText()
}
