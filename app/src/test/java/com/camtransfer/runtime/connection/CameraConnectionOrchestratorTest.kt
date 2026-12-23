package com.camtransfer.runtime.connection

import com.camtransfer.ble.CameraVendorBleProfile
import com.camtransfer.media.wifi.productionCompatibilityRegistry
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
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
    fun productionConnectionEmitsEachBarrierTransitionWithStableCorrelation() = runTest {
        val sink = RecordingCameraRuntimeTelemetrySink()
        val orchestrator = orchestrator(ScriptedEngine(), telemetry = sink)

        orchestrator.connect().close("done")

        assertEquals(CameraRuntimeEvent.CONNECTION_BARRIER_STARTED, sink.events.first().event)
        assertEquals(CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED, sink.events.last().event)
        assertEquals(
            CameraConnectionBarrier.entries.size,
            sink.events(CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED).size,
        )
        assertEquals(
            CameraConnectionBarrier.entries.size,
            sink.events(CameraRuntimeEvent.CONNECTION_BARRIER_STARTED).size,
        )
        assertTrue(sink.events.all { it.context.generation == 7L })
        assertTrue(sink.events.all { it.correlations.commandID != null })
    }

    @Test
    fun productionConnectionEmitsBarrierFailureWithoutFailureDetail() = runTest {
        val sink = RecordingCameraRuntimeTelemetrySink()
        val orchestrator = orchestrator(ScriptedEngine(failAt = "authorizeTransfer"), telemetry = sink)

        expectConnectionFailure { orchestrator.connect() }

        val failed = sink.events(CameraRuntimeEvent.CONNECTION_BARRIER_FAILED).single()
        assertEquals("TRANSFER_AUTHORIZED", failed.evidence.commandType?.value)
        assertTrue(failed.evidence.errorType != null)
        assertFalse(failed.render().contains("authorizeTransfer failed"))
    }

    @Test
    fun rememberedEndpointPlanAuditsDirectAddressThenOfficialScanFallbackWithoutHiddenEngineRetry() = runTest {
        val engine = ScriptedEngine(
            failBleEndpointStrategies = setOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS),
        )
        val orchestrator = orchestrator(engine)

        val prepared = orchestrator.connect()

        assertEquals(
            listOf(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
            ),
            engine.bleEndpointStrategies,
        )
        assertEquals(
            listOf(
                CameraBleEndpointAttempt(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS, false, "direct address unavailable"),
                CameraBleEndpointAttempt(BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN, true),
            ),
            orchestrator.executionState.bleEndpointAttempts,
        )
        assertEquals(2, engine.calls.count { it == "discover" })
        assertEquals(2, engine.calls.count { it == "resolveIdentity" })
        assertEquals(2, engine.calls.count { it == "reconnectOrPair" })
        assertEquals(listOf("direct-ble"), engine.cleanupBatches.first())
        prepared.close("done")
    }

    @Test
    fun rememberedEndpointFallbackStopsImmediatelyForStaleGeneration() = runTest {
        var current = true
        val engine = ScriptedEngine(
            failBleEndpointStrategies = setOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS),
            afterCall = { call -> if (call == "reconnectOrPair") current = false },
        )
        val orchestrator = orchestrator(engine, isCurrent = { current })

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertEquals(listOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS), engine.bleEndpointStrategies)
        assertEquals(1, engine.calls.count { it == "discover" })
    }

    @Test
    fun rememberedDirectEndpointTimeoutFallsBackButOfficialScanTimeoutIsTerminal() = runTest {
        val engine = ScriptedEngine(delayAt = "discover")
        val orchestrator = orchestrator(
            engine,
            endpointTimeoutMillis = { 5L },
        )

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.TIMEOUT, failure.failure.kind)
        assertEquals(10L, currentTime)
        assertEquals(
            listOf(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
            ),
            engine.bleEndpointStrategies,
        )
        assertEquals(listOf(false, false), orchestrator.executionState.bleEndpointAttempts.map { it.succeeded })
    }

    @Test
    fun rememberedDirectEndpointCleanupFailureStopsBeforeOfficialScan() = runTest {
        val engine = ScriptedEngine(
            failBleEndpointStrategies = setOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS),
            cleanupFailsAtCall = 1,
        )
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.CLEANUP_INCOMPLETE, failure.failure.kind)
        assertEquals(listOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS), engine.bleEndpointStrategies)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun officialScanHandshakeFailureIsRecordedAndCleansItsGattBeforeTerminalFailure() = runTest {
        val engine = ScriptedEngine(
            failBleEndpointStrategies = setOf(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
            ),
        )
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals("BLE_CONNECTION_FAILED", failure.failure.kind.name)
        assertEquals(
            listOf(
                CameraBleEndpointAttempt(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS, false, "direct address unavailable"),
                CameraBleEndpointAttempt(BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN, false, "direct address unavailable"),
            ),
            orchestrator.executionState.bleEndpointAttempts,
        )
        assertEquals(listOf(listOf("direct-ble"), listOf("direct-ble")), engine.cleanupBatches.take(2))
        assertEquals(2, engine.cleanupCalls)
    }

    @Test
    fun gatt133IsAConnectionFailureWithoutClaimingCameraRejectedRegistration() = runTest {
        val engine = ScriptedEngine(
            failBleEndpointStrategies = BleEndpointStrategyID.entries.toSet(),
            bleEndpointFailureCause = Exception("GATT连接失败 status=133"),
        )
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals("BLE_CONNECTION_FAILED", failure.failure.kind.name)
        assertEquals(CameraConnectionBarrier.PAIRED_OR_RECONNECTED, failure.failure.barrier)
        assertEquals(2, engine.cleanupCalls)
        assertFalse(engine.calls.contains("authorizeTransfer"))
    }

    @Test
    fun explicitRegistrationRejectionRemainsTerminalWithoutTryingAnotherEndpoint() = runTest {
        val engine = ScriptedEngine(
            bleTerminalFailure = CameraConnectionFailureKind.PAIRING_REJECTED,
        )
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.PAIRING_REJECTED, failure.failure.kind)
        assertEquals(listOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS), engine.bleEndpointStrategies)
        assertFalse(engine.calls.contains("authorizeTransfer"))
    }

    @Test
    fun lateOfficialScanMatchStillHasIndependentGattHandshakeBudget() = runTest {
        val engine = ScriptedEngine(
            failBleEndpointStrategies = setOf(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS),
            delayMillisByEndpointStage = mapOf(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS to 1L,
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN to 11_000L,
            ),
            delayMillisByEndpointReconnect = mapOf(
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN to 30_000L,
            ),
        )
        val orchestrator = orchestrator(
            engine,
            endpointTimeoutMillis = { strategy ->
                if (strategy == BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS) 5L else 44_000L
            },
        )

        val prepared = orchestrator.connect()

        assertEquals(41_001L, currentTime)
        prepared.close("done")
    }

    @Test
    fun productionRegistryRejectsKnownGattProfileMissingAnyActivationCharacteristicBeforeActivation() = runTest {
        val required = setOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )

        for (pairingService in listOf(
            CameraVendorBleProfile.LEGACY_PAIR_SERVICE,
            CameraVendorBleProfile.MODERN_PAIR_SERVICE,
        )) {
            for (missing in required) {
                val engine = ScriptedEngine(
                    gattCompatibilityFamily = CameraCompatibilityFamily.LEGACY,
                    gattServices = setOf(pairingService),
                    gattCharacteristics = required - missing,
                )
                val orchestrator = CameraConnectionOrchestrator(
                    expectedCameraID = "camera-a",
                    connectionSessionID = UUID.randomUUID(),
                    generation = 1,
                    isCurrent = { true },
                    initialFacts = CameraCompatibilityFacts(
                        bootstrap = true,
                        pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                    ),
                    registry = productionCompatibilityRegistry(),
                    engine = engine,
                    timeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
                )

                val failure = expectConnectionFailure { orchestrator.connect() }

                assertEquals(CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY, failure.failure.kind)
                assertEquals(0, engine.calls.count { it == "activateWirelessGallery" })
                assertEquals(0, engine.calls.count { it == "authorizeTransfer" })
            }
        }
    }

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
    fun preparedSessionFromOrchestratorCachesCleanupFailureAcrossRepeatedAndConcurrentClose() = runTest {
        val engine = ScriptedEngine(cleanupFails = true)
        val prepared = orchestrator(engine).connect()

        val first = runCatching { prepared.close("first") }.exceptionOrNull()
        val repeated = runCatching { prepared.close("second") }.exceptionOrNull()
        val concurrent = List(4) { async { runCatching { prepared.close("parallel-$it") }.exceptionOrNull() } }.awaitAll()

        assertTrue(first != null)
        assertTrue(repeated === first)
        assertTrue(concurrent.all { it === first })
        assertEquals(1, engine.cleanupCalls)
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
    fun discoveryFailureUsesBleDiscoveryTaxonomy() = runTest {
        val orchestrator = orchestrator(ScriptedEngine(failAt = "discover"))

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.BLE_DISCOVERY_FAILED, failure.failure.kind)
        assertEquals(CameraConnectionBarrier.DISCOVERING, failure.failure.barrier)
    }

    @Test
    fun crossAttemptHandleFenceFailsStaleBeforeCompletingBarrier() = runTest {
        val engine = ScriptedEngine(foreignFenceAt = "authorizeTransfer")
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertFalse(orchestrator.executionState.completedBarriers.contains(CameraConnectionBarrier.TRANSFER_AUTHORIZED))
        assertEquals(1, engine.calls.count { it == "authorizeTransfer" })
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

        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, failure.failure.kind)
        assertTrue(failure.failure.detail.contains("timed out"))
        assertTrue(failure.cause is FujifilmEngineAttemptException)
        assertTrue(failure.cause?.cause is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(listOf("ptp-transport", "wifi", "ble"), engine.cleanedResources)
        assertEquals(1, engine.cleanupCalls)
    }

    @Test
    fun ptpInitFallsBackToZeroIpVariantWithoutReplayingCompletedTransport() = runTest {
        val engine = ScriptedEngine(failPtpInitStrategies = setOf("current-baseline-client-ip"))
        val orchestrator = orchestrator(engine)

        val prepared = orchestrator.connect()

        assertEquals(1, engine.calls.count { it == "openPtpTransport" })
        assertEquals(
            listOf("current-baseline-client-ip", "current-baseline-zero-ip"),
            engine.ptpInitStrategies,
        )
        assertEquals(
            listOf("current-baseline-client-ip", "current-baseline-zero-ip"),
            orchestrator.executionState.ptpInitAttempts.map { it.strategy.value },
        )
        assertFalse(orchestrator.executionState.ptpInitAttempts.first().succeeded)
        assertTrue(orchestrator.executionState.ptpInitAttempts.last().succeeded)
        prepared.close("done")
    }

    @Test
    fun baselineWifiJoinIsSingleAttemptEvenWhenOtherBarriersUseRetries() = runTest {
        val engine = ScriptedEngine(failAt = "joinCameraWifi")
        val orchestrator = orchestrator(engine, useBaselineRetryPolicy = true)

        expectConnectionFailure { orchestrator.connect() }

        assertEquals(1, engine.calls.count { it == "joinCameraWifi" })
    }

    @Test
    fun baselineCameraOpenRunsFiveCompleteTransportAndInitRoundsWithLinearBackoff() = runTest {
        val engine = ScriptedEngine(failPtpInitStrategies = setOf(
            "current-baseline-client-ip",
            "current-baseline-zero-ip",
        ))
        val orchestrator = orchestrator(engine, useBaselineRetryPolicy = true)

        expectConnectionFailure { orchestrator.connect() }

        assertEquals(5, engine.calls.count { it == "openPtpTransport" })
        assertEquals(10, engine.ptpInitStrategies.size)
        assertEquals(5_000, currentTime)
    }

    @Test
    fun completeRoundsRetryOpenSessionFailureFromFreshTransportAndInit() = runTest {
        val engine = ScriptedEngine(failOnceAt = "openCameraSession")

        val prepared = orchestrator(engine, useBaselineRetryPolicy = true).connect()

        assertEquals(2, engine.calls.count { it == "openPtpTransport" })
        assertEquals(2, engine.calls.count { it == "initializePtp" })
        assertEquals(2, engine.calls.count { it == "openCameraSession" })
        prepared.close("done")
    }

    @Test
    fun invalidFunctionEvidenceStopsAtFirstRoundWithoutBootstrap() = runTest {
        val engine = ScriptedEngine(afterCall = { stage ->
            if (stage == "inspectGalleryFunction") {
                com.camtransfer.protocol.CameraVendorOfficialGalleryStartupPolicy.selectFunctionVersion(1, 2)
            }
        })
        val result = runCatching { orchestrator(engine, useBaselineRetryPolicy = true).connect() }
        assertTrue(result.exceptionOrNull() is CameraConnectionException)
        assertEquals(1, engine.calls.count { it == "openPtpTransport" })
        assertFalse(engine.calls.contains("prepareGallerySession"))
    }

    @Test
    fun completeRoundsRetryRequiredFunctionInspectAndBootstrapFromFreshTransport() = runTest {
        listOf("inspectGalleryFunction", "prepareGallerySession").forEach { failedStage ->
            val engine = ScriptedEngine(failOnceAt = failedStage)

            val prepared = orchestrator(engine, useBaselineRetryPolicy = true).connect()

            assertEquals("$failedStage transport rounds", 2, engine.calls.count { it == "openPtpTransport" })
            assertEquals("$failedStage init rounds", 2, engine.calls.count { it == "initializePtp" })
            assertEquals("$failedStage attempts", 2, engine.calls.count { it == failedStage })
            prepared.close("done")
        }
    }

    @Test
    fun baselineCommandBarriersUseAtLeastFifteenSecondTimeouts() {
        val policy = CameraConnectionRetryPolicy.DEFAULT

        listOf(
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
        ).forEach { barrier ->
            assertTrue("$barrier timeout", policy.attemptTimeoutMillis(barrier, 1) >= 15_000L)
        }
    }

    @Test
    fun cameraOpenRetryModeIsExplicitAndNotInferredFromEqualAttemptCounts() = runTest {
        val engine = ScriptedEngine(failPtpInitStrategies = setOf(
            "current-baseline-client-ip", "current-baseline-zero-ip",
        ))
        val policy = CameraConnectionRetryPolicy(
            maxAttempts = 2,
            backoffMillis = 0,
            cameraOpenMode = CameraOpenRetryMode.COMPLETE_ROUNDS,
            cameraOpenMaxAttempts = 2,
            cameraOpenBackoffBaseMillis = 0,
        )

        expectConnectionFailure { orchestrator(engine, retryPolicy = policy).connect() }

        assertEquals(2, engine.calls.count { it == "openPtpTransport" })
        assertEquals(4, engine.ptpInitStrategies.size)
    }

    @Test
    fun pendingInitStillChecksGenerationBeforeAndAfterWire() = runTest {
        var currentChecks = 0
        val engine = ScriptedEngine()
        val orchestrator = orchestrator(engine, isCurrent = { ++currentChecks < 9 })

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertTrue(engine.ptpInitStrategies.size <= 1)
    }

    @Test
    fun staleGenerationAfterFirstInitWireCallStopsBeforeFallbackAndDoesNotRecordRejectedAttempt() = runTest {
        var current = true
        val engine = ScriptedEngine(afterCall = { if (it == "initializePtp") current = false })
        val orchestrator = orchestrator(engine, isCurrent = { current })

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertEquals(listOf("current-baseline-client-ip"), engine.ptpInitStrategies)
        assertTrue(orchestrator.executionState.ptpInitAttempts.isEmpty())
    }

    @Test
    fun identityMismatchAtPtpInitStopsBeforeFallbackAndDoesNotRecordRejectedAttempt() = runTest {
        val engine = ScriptedEngine(ptpInitTerminalFailure = CameraConnectionFailureKind.IDENTITY_MISMATCH)
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.IDENTITY_MISMATCH, failure.failure.kind)
        assertEquals(listOf("current-baseline-client-ip"), engine.ptpInitStrategies)
        assertTrue(orchestrator.executionState.ptpInitAttempts.isEmpty())
    }

    @Test
    fun ptpInitWireRejectionCleanupFailureKeepsInitFailureAndStopsBeforeFallback() = runTest {
        val engine = ScriptedEngine(
            failPtpInitStrategies = setOf("current-baseline-client-ip"),
            partialResourceAt = "initializePtp",
            cleanupFailsAtCall = 1,
        )
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, failure.failure.kind)
        assertEquals(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED, failure.failure.barrier)
        assertEquals(listOf("current-baseline-client-ip"), engine.ptpInitStrategies)
        assertTrue(failure.cause?.suppressedExceptions?.any { it.message == "cleanup failed" } == true)
    }

    @Test
    fun ptpInitTimeoutCleanupFailureKeepsInitFailureAndStopsBeforeFallback() = runTest {
        val engine = ScriptedEngine(
            delayAt = "initializePtp",
            partialResourceAt = "initializePtp",
            cleanupFailsAtCall = 1,
        )
        val orchestrator = orchestrator(
            engine,
            timeoutPolicy = CameraConnectionTimeoutPolicy(1),
        )

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, failure.failure.kind)
        assertEquals(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED, failure.failure.barrier)
        assertEquals(listOf("current-baseline-client-ip"), engine.ptpInitStrategies)
        assertTrue(failure.cause?.suppressedExceptions?.any { it.message == "cleanup failed" } == true)
    }

    @Test
    fun postInitPartialCleanupFailureIsRetriedByTerminalOwnerWithoutReclosingCleanedResources() = runTest {
        val engine = ScriptedEngine(
            partialFailureOnceAt = "openCameraSession",
            cleanupFailsAtCall = 1,
        )

        val failure = expectConnectionFailure {
            orchestrator(engine, useBaselineRetryPolicy = true).connect()
        }

        assertEquals(CameraConnectionFailureKind.PTP_TRANSPORT_FAILED, failure.failure.kind)
        assertEquals(1, engine.calls.count { it == "openCameraSession" })
        assertEquals(2, engine.cleanedResources.count { it == "attempt-openCameraSession" })
        assertEquals(1, engine.cleanedResources.count { it == "ptp-transport" })
    }

    @Test
    fun retryRoundCleanupDoesNotCloseAlreadyCleanedAttemptResourceAgain() = runTest {
        val engine = ScriptedEngine(
            partialFailureOnceAt = "openCameraSession",
        )

        val prepared = orchestrator(engine, useBaselineRetryPolicy = true).connect()

        assertEquals(1, engine.cleanedResources.count { it == "attempt-openCameraSession" })
        assertEquals(1, engine.cleanupBatches.count { it == listOf("ptp-transport") })
        prepared.close("done")
        assertEquals(1, engine.cleanedResources.count { it == "attempt-openCameraSession" })
    }

    @Test
    fun roundCleanupFailureKeepsPtpInitRejectionPrimaryAndStopsFurtherRounds() = runTest {
        val engine = ScriptedEngine(
            failPtpInitStrategies = setOf("current-baseline-client-ip", "current-baseline-zero-ip"),
            cleanupFailsAtCall = 1,
        )
        val failure = expectConnectionFailure {
            orchestrator(engine, useBaselineRetryPolicy = true).connect()
        }

        assertEquals(CameraConnectionFailureKind.PTP_INIT_REJECTED, failure.failure.kind)
        assertEquals(1, engine.calls.count { it == "openPtpTransport" })
        assertTrue(failure.suppressedExceptions.any { it.message == "cleanup failed" } ||
            failure.cause?.suppressedExceptions?.any { it.message == "cleanup failed" } == true)
    }

    @Test
    fun untypedPtpInitFailureStopsBeforeFallbackAndDoesNotCreateWireEvidence() = runTest {
        val engine = ScriptedEngine(untypedPtpInitFailure = true)
        val orchestrator = orchestrator(engine)

        expectConnectionFailure { orchestrator.connect() }

        assertEquals(listOf("current-baseline-client-ip"), engine.ptpInitStrategies)
        assertTrue(orchestrator.executionState.ptpInitAttempts.isEmpty())
    }

    @Test
    fun accessPointTimeoutUsesBarrierSpecificTaxonomy() = runTest {
        val engine = ScriptedEngine(delayAt = "activateWirelessGallery")
        val orchestrator = orchestrator(engine, timeoutPolicy = CameraConnectionTimeoutPolicy(1))

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.CAMERA_ACCESS_POINT_TIMEOUT, failure.failure.kind)
        assertEquals(CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY, failure.failure.barrier)
        assertTrue(failure.failure.detail.contains("timed out"))
        assertTrue(failure.cause is FujifilmEngineAttemptException)
    }

    @Test
    fun failedAttemptPartialResourceIsCleanedBeforeRetryAndNotCleanedAgain() = runTest {
        val engine = ScriptedEngine(partialFailureOnceAt = "authorizeTransfer")
        val orchestrator = orchestrator(engine, retryAttempts = 2)

        val prepared = orchestrator.connect()

        assertEquals(listOf(listOf("attempt-authorizeTransfer")), engine.cleanupBatches)
        prepared.close("done")
        assertEquals(
            listOf(
                listOf("attempt-authorizeTransfer"),
                listOf("gallery", "ptp-session", "ptp-transport", "wifi", "ble"),
            ),
            engine.cleanupBatches,
        )
    }

    @Test
    fun attemptCleanupFailureStopsRetryAndPreservesPrimaryFailure() = runTest {
        val engine = ScriptedEngine(
            partialFailureOnceAt = "authorizeTransfer",
            cleanupFailsAtCall = 1,
        )
        val orchestrator = orchestrator(engine, retryAttempts = 2)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING, failure.failure.kind)
        assertEquals(CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING, orchestrator.executionState.firstFailure?.kind)
        assertEquals(1, engine.calls.count { it == "authorizeTransfer" })
        assertEquals(2, engine.cleanupCalls)
        assertEquals(
            listOf(listOf("attempt-authorizeTransfer"), listOf("ble")),
            engine.cleanupBatches,
        )
        assertTrue(failure.cause?.suppressedExceptions?.any { it.message == "cleanup failed" } == true)
    }

    @Test
    fun galleryRetryUsesConfiguredBackoff() = runTest {
        val engine = ScriptedEngine(failOnceAt = "prepareGallerySession")
        val orchestrator = orchestrator(engine, retryAttempts = 2, retryBackoffMillis = 25)

        orchestrator.connect()

        assertEquals(2, engine.calls.count { it == "prepareGallerySession" })
        assertEquals(25, currentTime)
    }

    @Test
    fun timedOutAttemptPartialResourceIsCleanedBeforeTerminalCleanup() = runTest {
        val engine = ScriptedEngine(delayAt = "prepareGallerySession", partialResourceAt = "prepareGallerySession")
        val orchestrator = orchestrator(engine, timeoutPolicy = CameraConnectionTimeoutPolicy(1))

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED, failure.failure.kind)
        assertTrue(failure.cause is FujifilmEngineAttemptException)
        assertEquals(listOf("attempt-prepareGallerySession"), (failure.cause as FujifilmEngineAttemptException).partialResources.map { it.resourceID })
        assertEquals(
            listOf(
                listOf("attempt-prepareGallerySession"),
                listOf("ptp-session", "ptp-transport", "wifi", "ble"),
            ),
            engine.cleanupBatches,
        )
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
    fun cancellationRemainsPrimaryWhenAttemptCleanupFails() = runTest {
        val engine = ScriptedEngine(
            cancelAt = "authorizeTransfer",
            partialResourceAt = "authorizeTransfer",
            cleanupFailsAtCall = 1,
        )
        val orchestrator = orchestrator(engine, retryAttempts = 2)
        val pending = async { orchestrator.connect() }
        runCurrent()

        pending.cancel()

        try {
            pending.await()
            error("expected cancellation")
        } catch (_: CancellationException) {
            // primary cancellation must propagate unchanged
        }
        assertEquals(CameraConnectionFailureKind.CANCELLED, orchestrator.executionState.firstFailure?.kind)
        assertEquals(1, engine.calls.count { it == "authorizeTransfer" })
        assertTrue(engine.cleanupCalls >= 1)
    }

    @Test
    fun staleGenerationRemainsPrimaryWhenAttemptCleanupFails() = runTest {
        var current = true
        val engine = ScriptedEngine(
            partialResourceAt = "reconnectOrPair",
            cleanupFailsAtCall = 1,
            afterCall = { call -> if (call == "reconnectOrPair") current = false },
        )
        val orchestrator = orchestrator(engine, retryAttempts = 2, isCurrent = { current })

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, failure.failure.kind)
        assertEquals(CameraConnectionFailureKind.STALE_GENERATION, orchestrator.executionState.firstFailure?.kind)
        assertTrue(failure.suppressedExceptions.any { it.message == "cleanup failed" } ||
            failure.cause?.suppressedExceptions?.any { it.message == "cleanup failed" } == true)
        assertEquals(1, engine.calls.count { it == "reconnectOrPair" })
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

    @Test
    fun productionPlanRetriesWifiBarrierWithoutRepeatingBleActivation() = runTest {
        val engine = ScriptedEngine(
            failOnceAt = "joinCameraWifi",
            gattCompatibilityFamily = CameraCompatibilityFamily.LEGACY,
            gattServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
            gattCharacteristics = setOf(
                CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
                CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
                CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
                CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
                CameraVendorBleProfile.AP_STATE_CHAR,
            ),
        )
        val identity = UUID.randomUUID()
        val orchestrator = CameraConnectionOrchestrator(
            expectedCameraID = "camera-a",
            connectionSessionID = identity,
            generation = 1,
            isCurrent = { true },
            initialFacts = CameraCompatibilityFacts(
                bootstrap = true,
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
            ),
            registry = productionCompatibilityRegistry(),
            engine = engine,
            timeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
        )

        orchestrator.connect()

        assertEquals(2, engine.calls.count { it == "joinCameraWifi" })
        assertEquals(1, engine.calls.count { it == "reconnectOrPair" })
        assertEquals(1, engine.calls.count { it == "activateWirelessGallery" })
    }

    @Test
    fun gattRevisionMergesLiveFamilyModelFirmwareAndOnlyObservedAdvertisementServices() = runTest {
        val advertised = CameraVendorBleProfile.MODERN_SECURE_ADVERT
        val engine = ScriptedEngine(
            gattServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
            gattCharacteristics = setOf(
                CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
                CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
                CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
                CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
                CameraVendorBleProfile.AP_STATE_CHAR,
            ),
            gattCompatibilityFamily = CameraCompatibilityFamily.RED,
            gattModelName = "X-CAMERA",
            gattFirmwareVersion = "1.23",
            advertisedServices = setOf(advertised),
        )
        val orchestrator = CameraConnectionOrchestrator(
            expectedCameraID = "camera-a",
            connectionSessionID = UUID.fromString("00000000-0000-0000-0000-000000000100"),
            generation = 7,
            isCurrent = { true },
            initialFacts = CameraCompatibilityFacts(
                bootstrap = true,
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
            ),
            registry = productionCompatibilityRegistry(wifiAttemptTimeoutMillis = 45_000L),
            engine = engine,
            timeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
        )

        orchestrator.connect().close("done")

        assertEquals(CameraCompatibilityFamily.RED, orchestrator.executionState.facts.compatibilityFamily)
        assertEquals("X-CAMERA", orchestrator.executionState.facts.modelName)
        assertEquals("1.23", orchestrator.executionState.facts.firmwareVersion)
        assertEquals(setOf(advertised), orchestrator.executionState.facts.advertisedServices)
        assertEquals(listOf(ActivationStrategyID.MODERN_IMAGE_TRANSFER), engine.activationStrategies)
        assertEquals(
            ActivationStrategyID.MODERN_IMAGE_TRANSFER,
            orchestrator.executionState.revisionHistory.last().newStrategies.activation,
        )
    }

    @Test
    fun pairedGattIdentitiesMustBothMatchExpectedCamera() = runTest {
        val engine = ScriptedEngine(gattIdentity = "camera-b", targetRecordIdentity = "camera-b")
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.IDENTITY_MISMATCH, failure.failure.kind)
        assertFalse(orchestrator.executionState.completedBarriers.contains(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertEquals(listOf("ble"), engine.cleanedResources)
    }

    @Test
    fun provisionalPairingRecordIdentityCanReachGattWhereCanonicalIdentityMustMatch() = runTest {
        val engine = ScriptedEngine(
            identity = "stored-canonical-id",
            preparedIdentity = "camera-a",
            identityKind = CameraResolvedIdentityKind.PROVISIONAL_FROM_PAIRING_RECORD,
            gattIdentity = "camera-a",
            targetRecordIdentity = "camera-a",
        )

        orchestrator(engine).connect()

        assertTrue(engine.calls.contains("reconnectOrPair"))
    }

    @Test
    fun provisionalIdentityDoesNotWeakenFinalGattIdentityCheck() = runTest {
        val engine = ScriptedEngine(
            identity = "stored-canonical-id",
            identityKind = CameraResolvedIdentityKind.PROVISIONAL_FROM_PAIRING_RECORD,
            gattIdentity = "camera-b",
            targetRecordIdentity = "camera-b",
        )

        val orchestrator = orchestrator(engine)
        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.IDENTITY_MISMATCH, failure.failure.kind)
        assertFalse(orchestrator.executionState.completedBarriers.contains(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
    }

    @Test
    fun preparedIdentityMismatchDoesNotCompleteGalleryBarrierAndCleansGalleryResource() = runTest {
        val engine = ScriptedEngine(preparedIdentity = "camera-b")
        val orchestrator = orchestrator(engine)

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.IDENTITY_MISMATCH, failure.failure.kind)
        val cameraOpenBarriers = setOf(
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
        )
        assertTrue(orchestrator.executionState.completedBarriers.intersect(cameraOpenBarriers).isEmpty())
        assertEquals(2, orchestrator.executionState.plan.revision)
        assertEquals(
            listOf(CameraPlanRevisionCheckpoint.GATT_DISCOVERY),
            orchestrator.executionState.revisionHistory.map { it.checkpoint },
        )
        assertEquals(null, orchestrator.executionState.facts.successfulInit)
        assertEquals(null, orchestrator.executionState.facts.operationTransport)
        assertEquals(null, orchestrator.executionState.facts.functionEvidence)
        assertEquals(listOf("gallery", "ptp-session", "ptp-transport", "wifi", "ble"), engine.cleanedResources)
    }

    @Test
    fun notRequiredFunctionNegotiationCompletesBarrierWithoutRevisingPlan() = runTest {
        val engine = ScriptedEngine(functionNotRequired = true)
        val orchestrator = orchestrator(engine)

        val prepared = orchestrator.connect()

        assertTrue(orchestrator.executionState.completedBarriers.contains(CameraConnectionBarrier.FUNCTION_NEGOTIATED))
        assertEquals(3, orchestrator.executionState.plan.revision)
        assertEquals(
            listOf(CameraPlanRevisionCheckpoint.GATT_DISCOVERY, CameraPlanRevisionCheckpoint.PTP_INIT),
            orchestrator.executionState.revisionHistory.map { it.checkpoint },
        )
        prepared.close("done")
    }

    @Test
    fun unsupportedInitialFactsFailTypedInConnectWithoutEngineOrCleanupCalls() = runTest {
        val engine = ScriptedEngine()
        val orchestrator = CameraConnectionOrchestrator(
            expectedCameraID = "camera-a",
            connectionSessionID = UUID.fromString("00000000-0000-0000-0000-000000000100"),
            generation = 7,
            isCurrent = { true },
            initialFacts = CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.LEGACY),
            registry = registry(1),
            engine = engine,
            timeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
        )

        val failure = expectConnectionFailure { orchestrator.connect() }

        assertEquals(CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY, failure.failure.kind)
        assertEquals(failure.failure, orchestrator.executionState.firstFailure)
        assertTrue(engine.calls.isEmpty())
        assertEquals(0, engine.cleanupCalls)
    }

    @Test
    fun orchestratorRejectsSecondConnectOnTheSameInstance() = runTest {
        val engine = ScriptedEngine()
        val orchestrator = orchestrator(engine)

        val prepared = orchestrator.connect()
        val rejected = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.test.runTest { orchestrator.connect() }
        }

        assertTrue(rejected.message.orEmpty().contains("one-shot"))
        assertEquals(1, engine.calls.count { it == "discover" })
        prepared.close("done")
    }

    @Test
    fun orchestratorRejectsConcurrentConnectOnTheSameInstance() = runTest {
        val engine = ScriptedEngine(cancelAt = "authorizeTransfer")
        val orchestrator = orchestrator(engine)
        val first = async { orchestrator.connect() }
        runCurrent()

        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.test.runTest { orchestrator.connect() }
        }
        first.cancel()
    }

    private fun orchestrator(
        engine: ScriptedEngine,
        retryAttempts: Int = 1,
        retryBackoffMillis: Long = if (retryAttempts == 1) 1 else 0,
        isCurrent: () -> Boolean = { true },
        timeoutPolicy: CameraConnectionTimeoutPolicy = CameraConnectionTimeoutPolicy(1_000),
        useBaselineRetryPolicy: Boolean = false,
        retryPolicy: CameraConnectionRetryPolicy? = null,
        endpointTimeoutMillis: (BleEndpointStrategyID) -> Long = { timeoutPolicy.attemptTimeoutMillis },
        telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    ): CameraConnectionOrchestrator {
        val registry = registry(retryAttempts, retryBackoffMillis, useBaselineRetryPolicy, retryPolicy)
        return CameraConnectionOrchestrator(
            expectedCameraID = "camera-a",
            connectionSessionID = UUID.fromString("00000000-0000-0000-0000-000000000100"),
            generation = 7,
            isCurrent = isCurrent,
            initialFacts = CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.RED),
            registry = registry,
            engine = engine,
            timeoutPolicy = timeoutPolicy,
            endpointTimeoutMillis = endpointTimeoutMillis,
            telemetry = telemetry,
        )
    }

    private fun registry(
        retryAttempts: Int,
        retryBackoffMillis: Long = if (retryAttempts == 1) 1 else 0,
        useBaselineRetryPolicy: Boolean = false,
        retryPolicy: CameraConnectionRetryPolicy? = null,
    ): CameraCompatibilityRegistry {
        val strategies = if (retryPolicy != null) CameraConnectionStrategies.baseline(emptySet()).copy(retryPolicy = retryPolicy)
        else if (useBaselineRetryPolicy) CameraConnectionStrategies.baseline(emptySet()) else {
            CameraConnectionStrategies.baseline(emptySet()).copy(
                retryPolicy = CameraConnectionRetryPolicy(retryAttempts, retryBackoffMillis),
            )
        }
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
        private val identityKind: CameraResolvedIdentityKind = CameraResolvedIdentityKind.CANONICAL,
        private val preparedIdentity: String = identity,
        private val gattIdentity: String = identity,
        private val targetRecordIdentity: String = gattIdentity,
        private val failAt: String? = null,
        private val failOnceAt: String? = null,
        private val partialFailureOnceAt: String? = null,
        private val delayAt: String? = null,
        private val partialResourceAt: String? = null,
        private val cancelAt: String? = null,
        private val cleanupFails: Boolean = false,
        private val cleanupFailsAtCall: Int? = null,
        private val functionNotRequired: Boolean = false,
        private val foreignFenceAt: String? = null,
        private val failPtpInitStrategies: Set<String> = emptySet(),
        private val ptpInitTerminalFailure: CameraConnectionFailureKind? = null,
        private val untypedPtpInitFailure: Boolean = false,
        private val gattServices: Set<UUID> = setOf(SERVICE),
        private val gattCharacteristics: Set<UUID> = setOf(CHARACTERISTIC),
        private val gattCompatibilityFamily: CameraCompatibilityFamily? = null,
        private val gattModelName: String? = null,
        private val gattFirmwareVersion: String? = null,
        private val advertisedServices: Set<UUID> = emptySet(),
        private val failBleEndpointStrategies: Set<BleEndpointStrategyID> = emptySet(),
        private val bleEndpointFailureCause: Throwable? = null,
        private val bleTerminalFailure: CameraConnectionFailureKind? = null,
        private val delayMillisByEndpointStage: Map<BleEndpointStrategyID, Long> = emptyMap(),
        private val delayMillisByEndpointReconnect: Map<BleEndpointStrategyID, Long> = emptyMap(),
        private val afterCall: (String) -> Unit = {},
    ) : FujifilmProtocolEngine {
        val calls = mutableListOf<String>()
        val cleanedResources = mutableListOf<String>()
        val cleanupBatches = mutableListOf<List<String>>()
        val ptpInitStrategies = mutableListOf<String>()
        val activationStrategies = mutableListOf<ActivationStrategyID>()
        val bleEndpointStrategies = mutableListOf<BleEndpointStrategyID>()
        var cleanupCalls = 0
        var catalogCalls = 0
        private val attempts = mutableMapOf<String, Int>()

        override suspend fun discover(attempt: FujifilmConnectionAttempt): DiscoveredEndpoint {
            bleEndpointStrategies += attempt.bleEndpointStrategy
            delayMillisByEndpointStage[attempt.bleEndpointStrategy]?.let { delay(it) }
            return DiscoveredEndpoint(attempt.fence(), step(
                "discover",
                CameraConnectionEvidence.DiscoveryCompleted(attempt.plan.revision, "red-family", 1),
            ).evidence)
        }

        override suspend fun resolveIdentity(discovered: DiscoveredEndpoint, attempt: FujifilmConnectionAttempt) = ResolvedCamera(attempt.fence(), step(
            "resolveIdentity",
            CameraConnectionEvidence.IdentityResolved(
                attempt.plan.revision,
                "red-family",
                identity,
                CameraBleEndpointEvidence("endpoint-digest"),
                CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "advertisement"),
                identityKind,
            ),
        ).evidence)

        override suspend fun reconnectOrPair(camera: ResolvedCamera, attempt: FujifilmConnectionAttempt): BleSession {
            delayMillisByEndpointReconnect[attempt.bleEndpointStrategy]?.let { delay(it) }
            bleTerminalFailure?.let { kind ->
                throw CameraConnectionException(
                    CameraConnectionFailure(kind, CameraConnectionBarrier.PAIRED_OR_RECONNECTED, "camera explicitly rejected registration"),
                )
            }
            if (attempt.bleEndpointStrategy in failBleEndpointStrategies) {
                val resource = TestResource("direct-ble")
                attempt.acquired(resource)
                calls += "reconnectOrPair"
                afterCall("reconnectOrPair")
                throw FujifilmBleEndpointAttemptException(
                    attempt.bleEndpointStrategy,
                    "direct address unavailable",
                    cause = bleEndpointFailureCause,
                    partialResources = listOf(resource),
                )
            }
            if (partialResourceAt == "reconnectOrPair") {
                attempt.acquired(TestResource("attempt-reconnectOrPair"))
            }
            val step = step(
                "reconnectOrPair",
                CameraConnectionEvidence.PairedOrReconnected(
                    attempt.plan.revision,
                    "red-family",
                    gattIdentity,
                    targetRecordIdentity,
                    CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                    gattServices,
                    gattCharacteristics,
                    advertisedServices,
                    gattCompatibilityFamily,
                    gattModelName,
                    gattFirmwareVersion,
                ),
                TestResource("ble"),
            )
            return BleSession(outputFence("reconnectOrPair", attempt), step.evidence, requireNotNull(step.resource))
        }

        override suspend fun authorizeTransfer(ble: BleSession, attempt: FujifilmConnectionAttempt): TransferAuthorization {
            if (partialResourceAt == "authorizeTransfer") {
                attempt.acquired(TestResource("attempt-authorizeTransfer"))
            }
            val fence = if (foreignFenceAt == "authorizeTransfer") {
                attempt.fence().copy(generation = attempt.fence().generation + 1)
            } else {
                attempt.fence()
            }
            return TransferAuthorization(fence, step(
                "authorizeTransfer",
                CameraConnectionEvidence.TransferAuthorized(
                    attempt.plan.revision,
                    "red-gatt",
                    CameraTransferAuthorizationEvidence.EquivalentAuthorization("remembered-record"),
                ),
            ).evidence)
        }

        override suspend fun activateWirelessGallery(authorization: TransferAuthorization, attempt: FujifilmConnectionAttempt): CameraAccessPoint {
            activationStrategies += attempt.plan.activationStrategy
            return CameraAccessPoint(attempt.fence(), step(
                "activateWirelessGallery",
                CameraConnectionEvidence.CameraAccessPointReady(
                    attempt.plan.revision,
                    "red-gatt",
                    true,
                    CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
                ),
            ).evidence)
        }

        override suspend fun joinCameraWifi(accessPoint: CameraAccessPoint, attempt: FujifilmConnectionAttempt): WifiBinding {
            val step = step(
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
            return WifiBinding(outputFence("joinCameraWifi", attempt), step.evidence, requireNotNull(step.resource))
        }

        override suspend fun openPtpTransport(wifi: WifiBinding, attempt: FujifilmConnectionAttempt): PtpTransport {
            val step = step(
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
            return PtpTransport(outputFence("openPtpTransport", attempt), step.evidence, requireNotNull(step.resource))
        }

        override suspend fun initializePtp(transport: PtpTransport, attempt: FujifilmConnectionAttempt): InitializedPtp {
            ptpInitStrategies += attempt.ptpInitStrategy.value
            if (partialResourceAt == "initializePtp") attempt.acquired(TestResource("attempt-initializePtp"))
            ptpInitTerminalFailure?.let { kind ->
                throw CameraConnectionException(
                    CameraConnectionFailure(kind, CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED, "terminal init failure"),
                )
            }
            if (untypedPtpInitFailure) error("unexpected engine bug")
            if (attempt.ptpInitStrategy.value in failPtpInitStrategies) {
                throw FujifilmPtpInitWireException("${attempt.ptpInitStrategy.value} rejected")
            }
            return InitializedPtp(attempt.fence(), step(
                "initializePtp",
                CameraConnectionEvidence.PtpInitAcknowledged(
                    attempt.plan.revision, "red-gatt", attempt.ptpInitStrategy,
                    CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                ),
            ).evidence)
        }

        override suspend fun openCameraSession(initialized: InitializedPtp, attempt: FujifilmConnectionAttempt): OpenCameraSession {
            val step = step(
                "openCameraSession",
                CameraConnectionEvidence.PtpSessionOpened(attempt.plan.revision, "red-gatt", "ptp-session"),
                TestResource("ptp-session"),
            )
            return OpenCameraSession(outputFence("openCameraSession", attempt), step.evidence, requireNotNull(step.resource))
        }

        override suspend fun inspectGalleryFunction(session: OpenCameraSession, attempt: FujifilmConnectionAttempt) = NegotiatedGalleryFunction(attempt.fence(), step(
            "inspectGalleryFunction",
            CameraConnectionEvidence.FunctionNegotiated(
                attempt.plan.revision,
                "red-gatt",
                attempt.plan.negotiationStrategy,
                if (functionNotRequired) {
                    CameraNegotiationOutcome.NotRequired("camera family uses no function negotiation")
                } else {
                    CameraNegotiationOutcome.Required(CameraFunctionEvidence(1u, 2u, 2u))
                },
            ),
        ).evidence)

        override suspend fun prepareGallerySession(function: NegotiatedGalleryFunction, attempt: FujifilmConnectionAttempt): FujifilmPreparedGallerySession {
            if (partialResourceAt == "prepareGallerySession") {
                attempt.acquired(TestResource("attempt-prepareGallerySession"))
            }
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
                fence = attempt.fence(),
                evidence = step.evidence,
                identity = attempt.expectedIdentity.copy(cameraID = preparedIdentity),
                capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
                operations = NoOpOperations,
                resource = step.resource,
            )
        }

        override suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) {
            cleanupCalls += 1
            val cleaned = resources.map { it.resourceID }
            cleanupBatches += cleaned
            cleanedResources += cleaned
            if (cleanupFails || cleanupFailsAtCall == cleanupCalls) error("cleanup failed")
        }

        private suspend fun <E : CameraConnectionEvidence> step(
            name: String,
            evidence: E,
            resource: FujifilmConnectionResource? = null,
        ): ScriptedStep<E> {
            calls += name
            attempts[name] = attempts.getOrDefault(name, 0) + 1
            if (cancelAt == name) awaitCancellation()
            if (delayAt == name) {
                try {
                    delay(100)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                }
            }
            if (partialFailureOnceAt == name && attempts[name] == 1) {
                throw engineAttemptFailure(name, null, TestResource("attempt-$name"))
            }
            if (failAt == name || (failOnceAt == name && attempts[name] == 1)) error("$name failed")
            afterCall(name)
            return ScriptedStep(evidence, resource)
        }

        private fun engineAttemptFailure(
            name: String,
            cause: Throwable?,
            resource: FujifilmConnectionResource,
        ): Throwable {
            return FujifilmEngineAttemptException(
                "$name failed after acquiring a resource",
                cause,
                listOf(resource),
            )
        }

        private fun outputFence(name: String, attempt: FujifilmConnectionAttempt): FujifilmAttemptFence =
            if (foreignFenceAt == name) {
                attempt.fence().copy(generation = attempt.fence().generation + 1)
            } else {
                attempt.fence()
            }
    }

    private data class ScriptedStep<E : CameraConnectionEvidence>(
        val evidence: E,
        val resource: FujifilmConnectionResource? = null,
    )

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
