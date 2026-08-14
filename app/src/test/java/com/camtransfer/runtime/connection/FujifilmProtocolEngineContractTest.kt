package com.camtransfer.runtime.connection

import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlin.coroutines.coroutineContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FujifilmProtocolEngineContractTest {
    @Test
    fun protocolEngineEmitsTypedBarrierCauseWithInjectedRuntimeContext() = runTest {
        val attempt = testAttempt()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val context = telemetryContext(attempt)
        val backend = backendProxy { method ->
            when (method) {
                "discover" -> FujifilmDiscoveredEndpointResult(1, TestBackendHandle)
                else -> error("unexpected backend method: $method")
            }
        }
        val engine = DefaultFujifilmProtocolEngine(backend, sink, context)

        engine.discover(attempt)

        assertEquals(
            listOf(CameraRuntimeEvent.CONNECTION_BARRIER_STARTED, CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED),
            sink.events.map { it.event },
        )
        assertTrue(sink.events.all { it.context === context })
        assertTrue(sink.events.all { it.owner == CameraRuntimeOwner.PROTOCOL_ENGINE })
        assertTrue(sink.events.all { it.evidence.commandType?.value == "DISCOVERING" })
        assertEquals(CameraRuntimeOutcome.SUCCESS, sink.events.last().evidence.outcome)
        assertEquals(1, sink.events.mapNotNull { it.correlations.commandID }.distinct().size)
    }

    @Test
    fun unresolvedFactsAreRejectedWithTypedEvidenceBeforeBackendAndWithoutFactPayloads() = runTest {
        val attempt = testAttempt(
            requiredFacts = setOf(CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY),
            facts = CameraCompatibilityFacts(modelName = "credential-secret-model"),
        )
        val sink = RecordingCameraRuntimeTelemetrySink()
        val backend = backendProxy { method -> throw AssertionError("backend must not run: $method") }
        val engine = DefaultFujifilmProtocolEngine(backend, sink, telemetryContext(attempt))

        val failure = runCatching { engine.discover(attempt) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        val rejected = sink.events(CameraRuntimeEvent.CONNECTION_BARRIER_FAILED).single()
        assertEquals(CameraRuntimeOutcome.REJECTED, rejected.evidence.outcome)
        assertEquals("UNRESOLVED_REQUIRED_FACTS", rejected.evidence.errorType?.value)
        assertEquals("DISCOVERING", rejected.evidence.commandType?.value)
        assertFalse(rejected.render().contains("credential-secret-model"))
    }

    @Test
    fun protocolTelemetrySinkFailureDoesNotChangeBackendResult() = runTest {
        val attempt = testAttempt()
        val backend = backendProxy { method ->
            when (method) {
                "discover" -> FujifilmDiscoveredEndpointResult(1, TestBackendHandle)
                else -> error("unexpected backend method: $method")
            }
        }
        val engine = DefaultFujifilmProtocolEngine(
            backend,
            CameraRuntimeTelemetrySink { throw IllegalStateException("sink unavailable") },
            telemetryContext(attempt),
        )

        val discovered = engine.discover(attempt)

        assertEquals(1, discovered.evidence.endpointCount)
    }

    @Test
    fun protocolBackendFailureUsesTypedCommandCauseWithoutRenderingWireMessage() = runTest {
        val attempt = testAttempt()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val backend = backendProxy { method ->
            if (method == "discover") throw java.io.UncheckedIOException(
                java.io.EOFException("raw protocol bytes and credentials"),
            )
            error("unexpected backend method: $method")
        }
        val engine = DefaultFujifilmProtocolEngine(backend, sink, telemetryContext(attempt))

        val failure = runCatching { engine.discover(attempt) }.exceptionOrNull()

        assertTrue(failure is java.io.UncheckedIOException)
        val failed = sink.events(CameraRuntimeEvent.CONNECTION_BARRIER_FAILED).single()
        assertEquals(CameraRuntimeOutcome.FAILED, failed.evidence.outcome)
        assertEquals("IO_FAILURE", failed.evidence.errorType?.value)
        assertEquals("DISCOVERING", failed.evidence.commandType?.value)
        assertFalse(failed.render().contains("raw protocol bytes"))
    }
    @Test
    fun engineRejectsUnresolvedRequiredFactsBeforeCallingBackend() = runTest {
        val backend = Proxy.newProxyInstance(
            FujifilmProtocolEngineBackend::class.java.classLoader,
            arrayOf(FujifilmProtocolEngineBackend::class.java),
        ) { _, method, _ ->
            throw AssertionError("backend must not run: ${method.name}")
        } as FujifilmProtocolEngineBackend
        val engine = DefaultFujifilmProtocolEngine(backend)

        val failure = runCatching {
            engine.discover(
                testAttempt(
                    requiredFacts = setOf(CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY),
                    facts = CameraCompatibilityFacts(modelName = "X-T5"),
                ),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("COMPATIBILITY_FAMILY"))
    }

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
    fun preparedCleanupFailureIsStableAcrossRepeatedClose() = runTest {
        val cleanupFailure = IllegalStateException("physical cleanup failed")
        var attempts = 0
        val session = PreparedCameraSession.forTesting {
            attempts += 1
            throw cleanupFailure
        }

        val first = runCatching { session.close("first") }.exceptionOrNull()
        val second = runCatching { session.close("second") }.exceptionOrNull()

        assertTrue(first === cleanupFailure)
        assertTrue(second === cleanupFailure)
        assertEquals(1, attempts)
    }

    @Test
    fun concurrentPreparedCloseExecutesPhysicalCleanupOnceOnSuccessAndFailure() = runTest {
        var successfulAttempts = 0
        val successful = PreparedCameraSession.forTesting { successfulAttempts += 1 }
        List(8) { async { successful.close("success-$it") } }.awaitAll()
        assertEquals(1, successfulAttempts)

        val cleanupFailure = IllegalStateException("concurrent cleanup failed")
        var failedAttempts = 0
        val failed = PreparedCameraSession.forTesting {
            failedAttempts += 1
            throw cleanupFailure
        }
        val failures = List(8) { async { runCatching { failed.close("failure-$it") }.exceptionOrNull() } }.awaitAll()
        assertEquals(1, failedAttempts)
        assertTrue(failures.all { it === cleanupFailure })
    }

    @Test
    fun cancelledPreparedCloseCompletesPhysicalCleanupAndCachesRealSuccess() = runTest {
        var attempts = 0
        var completed = false
        val session = PreparedCameraSession.forTesting {
            attempts += 1
            delay(10)
            completed = true
        }
        val closing = launch { session.close("cancelled-caller") }
        runCurrent()

        closing.cancel()
        closing.join()

        session.close("normal-caller")
        assertTrue(completed)
        assertEquals(1, attempts)
    }

    @Test
    fun cancelledOwnershipCloseCachesRealCleanupFailure() = runTest {
        val cleanupFailure = IllegalStateException("real cleanup failure")
        var attempts = 0
        val owner = PreparedCameraSession.forTesting {
            attempts += 1
            delay(10)
            throw cleanupFailure
        }.transferOwnership()
        val closing = launch { runCatching { owner.close("cancelled-owner") } }
        runCurrent()

        closing.cancel()
        closing.join()

        val later = runCatching { owner.close("normal-owner") }.exceptionOrNull()
        assertTrue(later === cleanupFailure)
        assertEquals(1, attempts)
    }

    @Test
    fun preCancelledPreparedCloseStillCachesRealSuccess() = runTest {
        var attempts = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = PreparedCameraSession.forTesting {
            attempts += 1
            entered.complete(Unit)
            release.await()
        }
        val first = launch { session.close("first-prepared") }
        entered.await()
        val closing = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            session.close("pre-cancelled-prepared")
        }
        release.complete(Unit)
        first.join()
        closing.join()

        session.close("normal-prepared")
        assertEquals(1, attempts)
    }

    @Test
    fun preCancelledOwnershipCloseStillCachesRealFailure() = runTest {
        val cleanupFailure = IllegalStateException("pre-cancelled real failure")
        var attempts = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val owner = PreparedCameraSession.forTesting {
            attempts += 1
            entered.complete(Unit)
            release.await()
            throw cleanupFailure
        }.transferOwnership()
        val first = launch { runCatching { owner.close("first-owner") } }
        entered.await()
        val closing = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            runCatching { owner.close("pre-cancelled-owner") }
        }
        release.complete(Unit)
        first.join()
        closing.join()

        val later = runCatching { owner.close("normal-owner") }.exceptionOrNull()
        assertTrue(later === cleanupFailure)
        assertEquals(1, attempts)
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
    fun repeatedRegistrationOfTheSamePhysicalResourceIsIdempotent() {
        val attempt = testAttempt()
        val resource = TestConnectionResource("same-resource")

        attempt.acquired(resource)
        attempt.acquired(resource)

        assertEquals(listOf("same-resource"), attempt.resources().map { it.resourceID })
    }

    @Test
    fun cleanupKeepsLogicalResourcesButClosesEachPhysicalOwnerOnce() {
        val resources = listOf(
            TestConnectionResource("ptp-session", "ptp-owner"),
            TestConnectionResource("ptp-transport", "ptp-owner"),
            TestConnectionResource("wifi", "wifi-owner"),
        )

        assertEquals(
            listOf("ptp-session", "wifi"),
            resources.distinctPhysicalResourcesForCleanup().map { it.resourceID },
        )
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

    private fun testAttempt(
        requiredFacts: Set<CameraRequiredCompatibilityFact> = emptySet(),
        facts: CameraCompatibilityFacts = CameraCompatibilityFacts(),
    ): FujifilmConnectionAttempt {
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
                        strategies = CameraConnectionStrategies.baseline(requiredFacts),
                    ),
                ),
            ),
        ).plan
        return FujifilmConnectionAttempt(identity, facts, plan)
    }

    private fun telemetryContext(attempt: FujifilmConnectionAttempt) = CameraRuntimeTelemetryContext(
        sessionID = CameraRuntimeCorrelationID.of(attempt.expectedIdentity.sessionID.toString()),
        generation = attempt.expectedIdentity.generation,
        executionState = CameraRuntimeExecutionState.CONNECTING,
    )

    private fun backendProxy(result: (String) -> Any?): FujifilmProtocolEngineBackend =
        Proxy.newProxyInstance(
            FujifilmProtocolEngineBackend::class.java.classLoader,
            arrayOf(FujifilmProtocolEngineBackend::class.java),
        ) { _, method, _ -> result(method.name) } as FujifilmProtocolEngineBackend

    private data object TestBackendHandle : FujifilmBackendHandle

    private data class TestConnectionResource(
        override val resourceID: String,
        override val physicalOwnerID: String = resourceID,
    ) : FujifilmConnectionResource
}
