package com.camtransfer.runtime.connection

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun preparedSessionCleanupIsIdempotent() = runTest {
        var cleanups = 0
        val session = PreparedCameraSession.forTesting { cleanups += 1 }

        session.close("first")
        session.close("second")

        assertEquals(1, cleanups)
    }
}
