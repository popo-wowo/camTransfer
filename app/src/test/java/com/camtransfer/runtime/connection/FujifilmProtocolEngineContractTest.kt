package com.camtransfer.runtime.connection

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FujifilmProtocolEngineContractTest {
    @Test
    fun engineExposesOnlyOneAttemptConnectionMethodsAndNoCatalogMethod() {
        val names = FujifilmProtocolEngine::class.java.declaredMethods.map { it.name }.toSet()

        assertEquals(
            setOf(
                "discover", "resolveIdentity", "reconnectOrPair", "authorizeTransfer",
                "activateWirelessGallery", "joinCameraWifi", "openPtpTransport",
                "initializePtp", "openCameraSession", "inspectGalleryFunction",
                "prepareGallerySession", "cleanup",
            ),
            names,
        )
        assertFalse(names.any { it.contains("catalog", ignoreCase = true) || it.contains("loadGallery", ignoreCase = true) })
    }

    @Test
    fun engineMethodsConsumeTypedPreviousStageHandles() {
        val previousHandleByMethod = mapOf(
            "resolveIdentity" to "DiscoveredEndpoint",
            "reconnectOrPair" to "ResolvedCamera",
            "authorizeTransfer" to "BleSession",
            "activateWirelessGallery" to "TransferAuthorization",
            "joinCameraWifi" to "CameraAccessPoint",
            "openPtpTransport" to "WifiBinding",
            "initializePtp" to "PtpTransport",
            "openCameraSession" to "InitializedPtp",
            "inspectGalleryFunction" to "OpenCameraSession",
            "prepareGallerySession" to "NegotiatedGalleryFunction",
        )

        previousHandleByMethod.forEach { (methodName, expectedType) ->
            val parameterNames = FujifilmProtocolEngine::class.java.declaredMethods
                .single { it.name == methodName }
                .parameterTypes
                .map { it.simpleName }
            assertEquals(listOf(expectedType, "FujifilmConnectionAttempt", "Continuation"), parameterNames)
        }
        listOf("BleSession", "WifiBinding", "PtpTransport", "OpenCameraSession").forEach { typeName ->
            val type = Class.forName("com.camtransfer.runtime.connection.$typeName")
            assertTrue(FujifilmConnectionResource::class.java.isAssignableFrom(type))
        }
        Class.forName("com.camtransfer.runtime.connection.FujifilmEngineAttemptException")
    }

    @Test
    fun preparedSessionCleanupIsIdempotent() = runTest {
        var cleanups = 0
        val session = PreparedCameraSession.forTesting { cleanups += 1 }

        session.close("first")
        session.close("second")

        assertEquals(1, cleanups)
    }
}
