package com.camtransfer.runtime.connection

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraConnectionOrchestratorTest {
    @Test
    fun successExecutesExactAttemptsAndTwelveBarriersWithoutCatalog() = runTest {
        val engine = ScriptedEngine()
        val orchestrator = orchestrator(engine)

        val prepared = orchestrator.connect()

        assertEquals(
            listOf(
                "discover", "resolveIdentity", "reconnectOrPair", "authorizeTransfer",
                "activateWirelessGallery", "joinCameraWifi", "openPtpTransport",
                "initializePtp", "openCameraSession", "inspectGalleryFunction",
                "prepareGallerySession",
            ),
            engine.calls,
        )
        assertEquals(CameraConnectionBarrier.entries.toSet(), orchestrator.executionState.completedBarriers)
        assertEquals("camera-a", prepared.identity.cameraID)
        assertEquals(0, engine.catalogCalls)
        assertTrue(FujifilmProtocolEngine::class.java.methods.none {
            it.name.contains("catalog", ignoreCase = true) || it.name.contains("loadGallery", ignoreCase = true)
        })
        assertTrue(PreparedCameraSession::class.java.methods.none { it.name.contains("catalog", ignoreCase = true) })

        prepared.close("test")
        prepared.close("again")
        assertEquals(1, engine.cleanupCalls)
        assertEquals(listOf("gallery", "ptp-session", "ptp-transport", "wifi", "ble"), engine.cleanedResources)
    }

    @Test
    fun identityMismatchStopsBeforePairing() = runTest {
        val engine = ScriptedEngine(identity = "camera-b")
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.IDENTITY_MISMATCH, failure.failure.kind)
        assertEquals(listOf("discover", "resolveIdentity"), engine.calls)
        assertEquals(failure.failure, orchestrator.executionState.firstFailure)
    }

    @Test
    fun staleGenerationStopsBeforeRecordingReturnedEvidence() = runTest {
        var current = true
        val engine = ScriptedEngine(afterCall = { call -> if (call == "reconnectOrPair") current = false })
        val orchestrator = orchestrator(engine, isCurrent = { current })

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertFalse(orchestrator.executionState.completedBarriers.contains(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertEquals(listOf("ble"), engine.cleanedResources)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun timeoutIsOwnedByOrchestratorAndCleansPartialResourcesInReverseOnce() = runTest {
        val engine = ScriptedEngine(delayAt = "initializePtp")
        val orchestrator = orchestrator(
            engine,
            timeoutPolicy = CameraConnectionTimeoutPolicy(attemptTimeoutMillis = 1),
        )

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.TIMEOUT, failure.failure.kind)
        assertEquals(listOf("ptp-transport", "wifi", "ble"), engine.cleanedResources)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun cancellationPropagatesAndStillCleansPartialResources() = runTest {
        val engine = ScriptedEngine(cancelAt = "authorizeTransfer")
        val orchestrator = orchestrator(engine)
        val pending = async { orchestrator.connect() }
        runCurrent()

        pending.cancel()

        try {
            pending.await()
            error("expected cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(CameraConnectionFailureKind.CANCELLED, orchestrator.executionState.firstFailure?.kind)
        assertEquals(listOf("ble"), engine.cleanedResources)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun cleanupFailureCannotReplaceFirstConnectionFailure() = runTest {
        val engine = ScriptedEngine(failAt = "initializePtp", cleanupFails = true)
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, failure.failure.kind)
        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, orchestrator.executionState.firstFailure?.kind)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun retryInvokesOnlyFailedEngineMethodAgain() = runTest {
        val engine = ScriptedEngine(failOnceAt = "authorizeTransfer")
        val orchestrator = orchestrator(engine, retryAttempts = 2)

        orchestrator.connect()

        assertEquals(2, engine.calls.count { it == "authorizeTransfer" })
        assertEquals(1, engine.calls.count { it == "reconnectOrPair" })
        assertEquals(1, engine.calls.count { it == "activateWirelessGallery" })
    }

    private fun orchestrator(
        engine: ScriptedEngine,
        retryAttempts: Int = 1,
        isCurrent: () -> Boolean = { true },
        timeoutPolicy: CameraConnectionTimeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
    ): CameraConnectionOrchestrator {
        val registry = registry(retryAttempts)
        return CameraConnectionOrchestrator(
            expectedCameraID = "camera-a",
            connectionSessionID = UUID.fromString("00000000-0000-0000-0000-000000000100"),
            generation = 7,
            isCurrent = isCurrent,
            initialFacts = CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.RED),
            registry = registry,
            engine = engine,
            timeoutPolicy = timeoutPolicy,
        )
    }

    private fun registry(retryAttempts: Int): CameraCompatibilityRegistry {
        val strategies = CameraConnectionStrategies.baseline().copy(
            retryPolicy = CameraConnectionRetryPolicy(retryAttempts, if (retryAttempts == 1) 1 else 0),
        )
        return CameraCompatibilityRegistry(
            schemaVersion = 1,
            version = 1,
            rules = listOf(
                CameraCompatibilityRule(
                    id = "red-family",
                    evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                    family = CameraCompatibilityFamily.RED,
                    supportStatus = CameraSupportStatus.VERIFIED,
                    provenance = CameraRuleProvenance("test", "family"),
                    strategies = strategies,
                ),
                CameraCompatibilityRule(
                    id = "red-gatt",
                    evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                    family = CameraCompatibilityFamily.RED,
                    requiredDiscoveredServices = setOf(SERVICE),
                    requiredDiscoveredCharacteristics = setOf(CHARACTERISTIC),
                    supportStatus = CameraSupportStatus.VERIFIED,
                    provenance = CameraRuleProvenance("test", "gatt"),
                    strategies = strategies,
                ),
            ),
        )
    }

    private suspend fun expectConnectionFailure(block: suspend () -> Unit): CameraConnectionException = try {
        block()
        error("expected CameraConnectionException")
    } catch (failure: CameraConnectionException) {
        failure
    }

    private class ScriptedEngine(
        private val identity: String = "camera-a",
        private val failAt: String? = null,
        private val failOnceAt: String? = null,
        private val delayAt: String? = null,
        private val cancelAt: String? = null,
        private val cleanupFails: Boolean = false,
        private val afterCall: (String) -> Unit = {},
    ) : FujifilmProtocolEngine {
        val calls = mutableListOf<String>()
        val cleanedResources = mutableListOf<String>()
        var cleanupCalls = 0
        var catalogCalls = 0
        private val attempts = mutableMapOf<String, Int>()

        override suspend fun discover(attempt: FujifilmConnectionAttempt) = step(
            "discover",
            CameraConnectionEvidence.DiscoveryCompleted(attempt.plan.revision, "red-family", 1),
        )

        override suspend fun resolveIdentity(attempt: FujifilmConnectionAttempt) = step(
            "resolveIdentity",
            CameraConnectionEvidence.IdentityResolved(
                attempt.plan.revision,
                "red-family",
                identity,
                CameraBleEndpointEvidence("endpoint-digest"),
                CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "advertisement"),
            ),
        )

        override suspend fun reconnectOrPair(attempt: FujifilmConnectionAttempt) = step(
            "reconnectOrPair",
            CameraConnectionEvidence.PairedOrReconnected(
                attempt.plan.revision,
                "red-family",
                identity,
                identity,
                CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                setOf(SERVICE),
                setOf(CHARACTERISTIC),
            ),
            TestResource("ble"),
        )

        override suspend fun authorizeTransfer(attempt: FujifilmConnectionAttempt) = step(
            "authorizeTransfer",
            CameraConnectionEvidence.TransferAuthorized(
                attempt.plan.revision,
                "red-gatt",
                CameraTransferAuthorizationEvidence.EquivalentAuthorization("remembered-record"),
            ),
        )

        override suspend fun activateWirelessGallery(attempt: FujifilmConnectionAttempt) = step(
            "activateWirelessGallery",
            CameraConnectionEvidence.CameraAccessPointReady(
                attempt.plan.revision,
                "red-gatt",
                true,
                CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
            ),
        )

        override suspend fun joinCameraWifi(attempt: FujifilmConnectionAttempt) = step(
            "joinCameraWifi",
            CameraConnectionEvidence.WifiBound(
                attempt.plan.revision,
                "red-gatt",
                "FUJIFILM-X-T5",
                "bssid-digest",
                CameraTargetNetworkEvidence("network-digest", true),
                "192.168.0.2",
                true,
            ),
            TestResource("wifi"),
        )

        override suspend fun openPtpTransport(attempt: FujifilmConnectionAttempt) = step(
            "openPtpTransport",
            CameraConnectionEvidence.PtpTransportConnected(
                attempt.plan.revision,
                "red-gatt",
                "192.168.0.1",
                55740,
                CameraTargetNetworkEvidence("network-digest", true),
            ),
            TestResource("ptp-transport"),
        )

        override suspend fun initializePtp(attempt: FujifilmConnectionAttempt) = step(
            "initializePtp",
            CameraConnectionEvidence.PtpInitAcknowledged(
                attempt.plan.revision,
                "red-gatt",
                attempt.plan.ptpInitStrategy,
                CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            ),
        )

        override suspend fun openCameraSession(attempt: FujifilmConnectionAttempt) = step(
            "openCameraSession",
            CameraConnectionEvidence.PtpSessionOpened(attempt.plan.revision, "red-gatt", "ptp-session"),
            TestResource("ptp-session"),
        )

        override suspend fun inspectGalleryFunction(attempt: FujifilmConnectionAttempt) = step(
            "inspectGalleryFunction",
            CameraConnectionEvidence.FunctionNegotiated(
                attempt.plan.revision,
                "red-gatt",
                attempt.plan.negotiationStrategy,
                CameraNegotiationOutcome.Required(CameraFunctionEvidence(1u, 2u, 2u)),
            ),
        )

        override suspend fun prepareGallerySession(attempt: FujifilmConnectionAttempt): FujifilmPreparedGallerySession {
            val step = step(
                "prepareGallerySession",
                CameraConnectionEvidence.GallerySessionPrepared(
                    attempt.plan.revision,
                    "red-gatt",
                    attempt.plan.galleryBootstrapStrategy,
                ),
                TestResource("gallery"),
            )
            return FujifilmPreparedGallerySession(
                evidence = step.evidence,
                identity = attempt.expectedIdentity,
                capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
                operations = NoOpOperations,
                resource = step.resource,
            )
        }

        override suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) {
            cleanupCalls += 1
            cleanedResources += resources.map { it.resourceID }
            if (cleanupFails) error("cleanup failed")
        }

        private suspend fun <E : CameraConnectionEvidence> step(
            name: String,
            evidence: E,
            resource: FujifilmConnectionResource? = null,
        ): FujifilmEngineStep<E> {
            calls += name
            attempts[name] = attempts.getOrDefault(name, 0) + 1
            if (cancelAt == name) awaitCancellation()
            if (delayAt == name) delay(100)
            if (failAt == name || (failOnceAt == name && attempts[name] == 1)) error("$name failed")
            afterCall(name)
            return FujifilmEngineStep(evidence, resource)
        }
    }

    private data class TestResource(override val resourceID: String) : FujifilmConnectionResource

    companion object {
        private val SERVICE = UUID.fromString("00000000-0000-0000-0000-000000000001")
        private val CHARACTERISTIC = UUID.fromString("00000000-0000-0000-0000-000000000002")
    }
}

private object NoOpOperations : CameraTransportOperations {
    override suspend fun queryCatalog(context: CameraCommandContext, query: CameraCatalogQuery): CameraCatalogSnapshot =
        error("Catalog must not run during connection")
    override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
    override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun writeOriginal(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED
    override suspend fun close(reason: String): PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED
}
