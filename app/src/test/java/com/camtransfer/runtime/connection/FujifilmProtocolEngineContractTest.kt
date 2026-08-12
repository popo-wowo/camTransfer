package com.camtransfer.runtime.connection

import kotlinx.coroutines.test.runTest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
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

    @Test
    fun preparedSessionTransfersTheOnlyCleanupOwnerExactlyOnce() = runTest {
        var cleanups = 0
        val session = PreparedCameraSession.forTesting { cleanups += 1 }

        val owner = session.transferOwnership()
        session.close("prepared-after-handoff")
        owner.close("active-owner")
        owner.close("active-owner-again")

        assertEquals(1, cleanups)
        assertThrows(IllegalStateException::class.java) { session.transferOwnership() }
    }

    @Test
    fun failedInstallCanStillClosePreparedOwnerBeforeHandoff() = runTest {
        var cleanups = 0
        val session = PreparedCameraSession.forTesting { cleanups += 1 }

        session.close("install-failed")
        session.close("install-failed-again")

        assertEquals(1, cleanups)
    }

    @Test
    fun everyTypedStageHandleCarriesAnAttemptFence() {
        listOf(
            DiscoveredEndpoint::class.java,
            ResolvedCamera::class.java,
            BleSession::class.java,
            TransferAuthorization::class.java,
            CameraAccessPoint::class.java,
            WifiBinding::class.java,
            PtpTransport::class.java,
            InitializedPtp::class.java,
            OpenCameraSession::class.java,
            NegotiatedGalleryFunction::class.java,
        ).forEach { type ->
            assertTrue("${type.simpleName} must expose an AttemptFence", type.declaredFields.any {
                it.type.simpleName == "FujifilmAttemptFence"
            })
        }
    }

    @Test
    fun attemptResourceSnapshotsAreThreadSafeAndRejectBlankResourceIDs() {
        val attempt = testAttempt()
        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(100)
        repeat(100) { index ->
            executor.execute {
                start.await()
                attempt.acquired(TestConnectionResource("resource-$index"))
                attempt.resources()
                done.countDown()
            }
        }

        start.countDown()
        done.await()
        executor.shutdown()

        assertEquals(100, attempt.resources().map { it.resourceID }.toSet().size)
        assertThrows(IllegalArgumentException::class.java) {
            attempt.acquired(TestConnectionResource(""))
        }
    }

    @Test
    fun inputFenceValidatorRejectsForeignSessionAndGenerationButAllowsOldPlanRevision() {
        val expected = com.camtransfer.runtime.CameraSessionIdentity(
            UUID.fromString("00000000-0000-0000-0000-000000000333"),
            "camera-a",
            com.camtransfer.runtime.CameraTransportKind.WIFI_PTP,
            3,
        )
        val validOldRevision = FujifilmAttemptFence(expected.sessionID, expected.generation, planRevision = 1)

        validOldRevision.requireInputFor(expected)
        assertThrows(FujifilmInputFenceException::class.java) {
            validOldRevision.copy(connectionSessionID = UUID.randomUUID()).requireInputFor(expected)
        }
        assertThrows(FujifilmInputFenceException::class.java) {
            validOldRevision.copy(generation = expected.generation + 1).requireInputFor(expected)
        }
    }

    @Test
    fun orchestratorPublicConstructorHasNoFenceTransformHook() {
        val fields = CameraConnectionOrchestrator::class.java.declaredFields.map { it.name }
        assertFalse(fields.any { it.contains("fenceTransform", ignoreCase = true) })
    }

    private fun testAttempt(): FujifilmConnectionAttempt {
        val identity = com.camtransfer.runtime.CameraSessionIdentity(
            UUID.fromString("00000000-0000-0000-0000-000000000222"),
            "camera-a",
            com.camtransfer.runtime.CameraTransportKind.WIFI_PTP,
            2,
        )
        val plan = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.RED),
            CameraCompatibilityRegistry(
                schemaVersion = 1,
                version = 1,
                rules = listOf(
                    CameraCompatibilityRule(
                        id = "red",
                        evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                        family = CameraCompatibilityFamily.RED,
                        supportStatus = CameraSupportStatus.VERIFIED,
                        provenance = CameraRuleProvenance("test", "thread-safe"),
                        strategies = CameraConnectionStrategies.baseline(),
                    ),
                ),
            ),
        ).plan
        return FujifilmConnectionAttempt(identity, CameraCompatibilityFacts(), plan)
    }

    private data class TestConnectionResource(override val resourceID: String) : FujifilmConnectionResource
}
