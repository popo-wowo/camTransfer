package com.camtransfer.runtime.connection

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.camtransfer.protocol.CameraVendorPtpInitPolicy
import com.camtransfer.protocol.InvalidGalleryVersion
import com.camtransfer.protocol.PtpOperationRejectedException
import com.camtransfer.protocol.PtpResponseCode

data class CameraConnectionTimeoutPolicy(
    val attemptTimeoutMillis: Long,
) {
    init {
        require(attemptTimeoutMillis > 0) { "attempt timeout must be positive" }
    }
}

class CameraConnectionException(
    val failure: CameraConnectionFailure,
    cause: Throwable? = null,
) : RuntimeException(failure.detail, cause)

private fun CameraConnectionException.hasPermanentNegotiationFailure(): Boolean =
    generateSequence(cause) { it.cause }.any {
        it is InvalidGalleryVersion || (it is PtpOperationRejectedException &&
            (it.responseCode == PtpResponseCode.OPERATION_NOT_SUPPORTED ||
                it.responseCode == PtpResponseCode.PARAMETER_NOT_SUPPORTED))
    }

private class AttemptCleanupException(
    val primary: Throwable,
    cleanupFailure: Throwable,
) : RuntimeException(primary.message, primary) {
    init {
        primary.addSuppressed(cleanupFailure)
        addSuppressed(cleanupFailure)
    }
}

class CameraConnectionOrchestrator(
    private val expectedCameraID: String,
    connectionSessionID: UUID,
    generation: Long,
    private val isCurrent: () -> Boolean,
    initialFacts: CameraCompatibilityFacts,
    private val registry: CameraCompatibilityRegistry,
    private val engine: FujifilmProtocolEngine,
    private val timeoutPolicy: CameraConnectionTimeoutPolicy,
    private val endpointTimeoutMillis: (BleEndpointStrategyID) -> Long = ::productionBleEndpointRouteTimeoutMillis,
    private val onExecutionChanged: (CameraConnectionExecutionSnapshot) -> Unit = {},
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
) {
    private val expectedIdentity = CameraSessionIdentity(
        sessionID = connectionSessionID,
        cameraID = expectedCameraID,
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )
    private val resources = mutableListOf<FujifilmConnectionResource>()
    private val cleanupOwner = TerminalCleanupOwner { reason ->
        if (resources.isNotEmpty()) engine.cleanup(resources.asReversed(), reason)
    }
    private val connectStarted = AtomicBoolean(false)
    private val telemetryStartedBarriers = mutableSetOf<CameraConnectionBarrier>()
    private val telemetryCompletedBarriers = mutableSetOf<CameraConnectionBarrier>()
    private var telemetryFailureEmitted = false

    val executionState: CameraConnectionExecutionState

    init {
        require(expectedCameraID.isNotBlank()) { "expected camera ID must not be blank" }
        val initialDecision = CameraConnectionPlanResolver.resolve(initialFacts, registry)
        executionState = CameraConnectionExecutionState.new(
            connectionSessionID,
            generation,
            initialFacts,
            initialDecision.plan,
        )
        publishExecution()
    }

    suspend fun connect(): PreparedCameraSession {
        check(connectStarted.compareAndSet(false, true)) { "connection orchestrator is one-shot" }
        try {
            if (executionState.plan.supportStatus == CameraSupportStatus.UNSUPPORTED) {
                throw failure(
                    CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY,
                    CameraConnectionBarrier.DISCOVERING,
                    "initial compatibility facts are unsupported",
                )
            }
            val endpoint = connectBleEndpoint()
            val discovered = endpoint.discovered
            record(discovered.evidence)
            val identity = endpoint.identity
            requireCurrent(CameraConnectionBarrier.IDENTITY_RESOLVED)
            if (identity.evidence.identityKind == CameraResolvedIdentityKind.CANONICAL &&
                identity.evidence.cameraID != expectedCameraID
            ) {
                throw failure(
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionBarrier.IDENTITY_RESOLVED,
                    "expected $expectedCameraID but resolved ${identity.evidence.cameraID}",
                )
            }
            record(identity.evidence)

            val paired = endpoint.paired
            if (paired.evidence.gattIdentity != expectedCameraID ||
                paired.evidence.targetRecordIdentity != expectedCameraID
            ) {
                throw failure(
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                    "paired GATT and target record identities must match expected camera",
                )
            }
            record(paired.evidence)
            reviseAfterGatt(paired.evidence)

            val authorization = execute(CameraConnectionBarrier.TRANSFER_AUTHORIZED) {
                requireInputFence(paired.fence, CameraConnectionBarrier.TRANSFER_AUTHORIZED)
                engine.authorizeTransfer(paired, it)
            }
            record(authorization.evidence)
            val accessPoint = execute(CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY) {
                requireInputFence(authorization.fence, CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY)
                engine.activateWirelessGallery(authorization, it)
            }
            record(accessPoint.evidence)
            val wifi = execute(CameraConnectionBarrier.WIFI_BOUND, resource = { it }) {
                requireInputFence(accessPoint.fence, CameraConnectionBarrier.WIFI_BOUND)
                engine.joinCameraWifi(accessPoint, it)
            }
            record(wifi.evidence)
            val cameraOpen = openCameraWithRetry(wifi)
            cameraOpen.resources.distinctBy { it.resourceID }.forEach { resources += it }
            record(cameraOpen.transport.evidence)
            record(cameraOpen.initialized.evidence)
            executionState.revisePlan(cameraOpen.ptpPlan, cameraOpen.ptpFacts)
            publishExecution()
            val session = cameraOpen.session
            record(session.evidence)
            val function = cameraOpen.function
            record(function.evidence)
            if (cameraOpen.functionPlan.revision > executionState.plan.revision) {
                executionState.revisePlan(cameraOpen.functionPlan, cameraOpen.functionFacts)
                publishExecution()
            }
            val gallery = cameraOpen.gallery
            executionState.complete(CameraConnectionBarrier.GALLERY_SESSION_PREPARED, gallery.evidence)
            publishExecution()
            executionState.complete(
                CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                CameraConnectionEvidence.PreparedCameraSession(
                    executionState.plan.revision,
                    executionState.plan.matchedRuleId ?: error("matched rule required"),
                    gallery.identity.sessionID.toString(),
                ),
            )
            publishExecution()
            return PreparedCameraSession(
                identity = gallery.identity,
                capabilities = gallery.capabilities,
                operations = gallery.operations,
                cleanup = { reason -> cleanupOnce(reason) },
            )
        } catch (cancelled: CancellationException) {
            executionState.recordFailure(
                CameraConnectionFailure(
                    CameraConnectionFailureKind.CANCELLED,
                    executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                    "connection cancelled",
                ),
            )
            publishExecution()
            cleanupAfterFailure("cancelled")
            throw cancelled
        } catch (connection: CameraConnectionException) {
            executionState.recordFailure(connection.failure)
            publishExecution()
            cleanupAfterFailure(connection.failure.detail)
            throw connection
        } catch (cause: Throwable) {
            val barrier = (cause as? CameraConnectionException)?.failure?.barrier
                ?: executionState.currentBarrier
                ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION
            val terminal = failure(failureKind(barrier), barrier, cause.message ?: "connection failed", cause)
            executionState.recordFailure(terminal.failure)
            publishExecution()
            cleanupAfterFailure(terminal.failure.detail)
            throw terminal
        }
    }

    private data class BleEndpointConnection(
        val discovered: DiscoveredEndpoint,
        val identity: ResolvedCamera,
        val paired: BleSession,
    )

    private suspend fun connectBleEndpoint(): BleEndpointConnection {
        var lastFailure: Throwable? = null
        for (strategy in executionState.plan.bleEndpointStrategies) {
            requireCurrent(CameraConnectionBarrier.DISCOVERING)
            val attempt = attempt(bleEndpointStrategy = strategy)
            try {
                val result = withTimeout(endpointTimeoutMillis(strategy)) {
                    val discovered = engine.discover(attempt)
                    requireFence(discovered.fence, CameraConnectionBarrier.DISCOVERING)
                    requireCurrent(CameraConnectionBarrier.DISCOVERING)
                    val identity = engine.resolveIdentity(discovered, attempt)
                    requireFence(identity.fence, CameraConnectionBarrier.IDENTITY_RESOLVED)
                    requireCurrent(CameraConnectionBarrier.IDENTITY_RESOLVED)
                    if (identity.evidence.identityKind == CameraResolvedIdentityKind.CANONICAL &&
                        identity.evidence.cameraID != expectedCameraID
                    ) {
                        throw failure(
                            CameraConnectionFailureKind.IDENTITY_MISMATCH,
                            CameraConnectionBarrier.IDENTITY_RESOLVED,
                            "expected $expectedCameraID but resolved ${identity.evidence.cameraID}",
                        )
                    }
                    val paired = engine.reconnectOrPair(identity, attempt)
                    attempt.acquired(paired)
                    requireFence(paired.fence, CameraConnectionBarrier.PAIRED_OR_RECONNECTED)
                    requireCurrent(CameraConnectionBarrier.PAIRED_OR_RECONNECTED)
                    BleEndpointConnection(discovered, identity, paired)
                }
                attempt.resources().distinctBy { it.resourceID }.forEach { resources += it }
                executionState.recordBleEndpointAttempt(CameraBleEndpointAttempt(strategy, true))
                return result
            } catch (timeout: TimeoutCancellationException) {
                val endpointFailure = FujifilmBleEndpointAttemptException(
                    strategy,
                    "$strategy timed out",
                    timeout,
                    attempt.resources(),
                )
                cleanupEndpointAttemptOrThrow(endpointFailure, attempt.resources())
                lastFailure = endpointFailure
                executionState.recordBleEndpointAttempt(
                    CameraBleEndpointAttempt(strategy, false, endpointFailure.message ?: "BLE endpoint timed out"),
                )
            } catch (cancelled: CancellationException) {
                cleanupAttemptResourcesPreservingPrimary(attempt.resources(), CameraConnectionBarrier.DISCOVERING, cancelled)
                throw cancelled
            } catch (connection: CameraConnectionException) {
                cleanupAttemptResourcesPreservingPrimary(attempt.resources(), connection.failure.barrier, connection)
                throw connection
            } catch (failure: Throwable) {
                val endpointFailure = failure as? FujifilmBleEndpointAttemptException
                if (endpointFailure == null || endpointFailure.strategy != strategy) throw failure
                cleanupEndpointAttemptOrThrow(
                    endpointFailure,
                    attempt.resources() + endpointFailure.partialResources,
                )
                lastFailure = failure
                executionState.recordBleEndpointAttempt(
                    CameraBleEndpointAttempt(strategy, false, failure.message ?: "BLE endpoint attempt failed"),
                )
            }
        }
        val terminal = lastFailure ?: error("connection plan has no BLE endpoint attempt")
        throw failure(
            if (terminal.cause is TimeoutCancellationException) {
                CameraConnectionFailureKind.TIMEOUT
            } else {
                CameraConnectionFailureKind.BLE_CONNECTION_FAILED
            },
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            terminal.message ?: "all BLE endpoint attempts failed",
            terminal,
        )
    }

    private suspend fun cleanupEndpointAttemptOrThrow(
        endpointFailure: FujifilmBleEndpointAttemptException,
        resources: List<FujifilmConnectionResource>,
    ) {
        try {
            cleanupAttemptResources(resources, CameraConnectionBarrier.DISCOVERING, endpointFailure)
        } catch (cleanupFailure: AttemptCleanupException) {
            throw failure(
                CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                endpointFailure.message ?: "BLE endpoint cleanup failed",
                cleanupFailure,
            )
        }
    }

    private suspend fun <T : FujifilmAttemptBound> execute(
        barrier: CameraConnectionBarrier,
        resource: (T) -> FujifilmConnectionResource? = { null },
        operation: suspend (FujifilmConnectionAttempt) -> T,
    ): T {
        var lastFailure: Throwable? = null
        val maxAttempts = executionState.plan.retryPolicy.maxAttemptsFor(barrier)
        for (attemptIndex in 0 until maxAttempts) {
            requireCurrent(barrier)
            val attempt = attempt()
            try {
                val result = withTimeout(executionState.plan.retryPolicy.attemptTimeoutMillis(barrier, timeoutPolicy.attemptTimeoutMillis)) { operation(attempt) }
                resource(result)?.let { attempt.acquired(it) }
                requireFence(result.fence, barrier)
                requireCurrent(barrier)
                attempt.resources().distinctBy { it.resourceID }.forEach { resources += it }
                return result
            } catch (timeout: TimeoutCancellationException) {
                val timeoutFailure = FujifilmEngineAttemptException(
                    "${barrier.name} timed out",
                    timeout,
                    attempt.resources(),
                )
                cleanupAttemptResources(timeoutFailure.partialResources, barrier, timeoutFailure)
                lastFailure = timeoutFailure
            } catch (cancelled: CancellationException) {
                cleanupAttemptResourcesPreservingPrimary(attempt.resources(), barrier, cancelled)
                throw cancelled
            } catch (connection: CameraConnectionException) {
                cleanupAttemptResourcesPreservingPrimary(attempt.resources(), barrier, connection)
                throw connection
            } catch (failure: Throwable) {
                lastFailure = cleanupAttemptFailure(failure, barrier, attempt.resources())
                if (lastFailure is CancellationException) throw lastFailure
                if (lastFailure is AttemptCleanupException) break
            }
            if (attemptIndex + 1 < maxAttempts &&
                executionState.plan.retryPolicy.backoffMillis > 0
            ) {
                kotlinx.coroutines.delay(executionState.plan.retryPolicy.backoffMillis)
            }
        }
        val attemptCleanupFailure = lastFailure as? AttemptCleanupException
        val primaryCause = attemptCleanupFailure?.primary
            ?: lastFailure
            ?: error("attempt failed without cause")
        val timedOut = primaryCause is TimeoutCancellationException || primaryCause.cause is TimeoutCancellationException
        throw failure(
            failureKind(barrier),
            barrier,
            if (timedOut) "${barrier.name} timed out" else primaryCause.message ?: "engine attempt failed",
            attemptCleanupFailure ?: primaryCause,
        )
    }

    private suspend fun initializePtpWithFallback(
        transport: PtpTransport,
        committedResources: MutableList<FujifilmConnectionResource>,
        roundState: CameraOpenRoundState,
    ): InitializedPtp {
        val variants = FujifilmPtpInitStrategyDispatcher.sequence(executionState.plan.ptpInitStrategy)
        var lastFailure: CameraConnectionException? = null
        variants.forEachIndexed { index, (strategyID, _) ->
            try {
                val initialized = executeOnce(
                    CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
                    ptpInitStrategy = PtpInitStrategyID(strategyID),
                    committedResources = committedResources,
                ) { attempt ->
                    requireInputFence(transport.fence, CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED)
                    engine.initializePtp(transport, attempt)
                }
                executionState.recordPtpInitAttempt(CameraPtpInitAttempt(initialized.evidence.strategy, succeeded = true))
                roundState.complete(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED)
                return initialized
            } catch (failure: CameraConnectionException) {
                if (!failure.isFallbackEligiblePtpInitRejection()) throw failure
                executionState.recordPtpInitAttempt(
                    CameraPtpInitAttempt(PtpInitStrategyID(strategyID), succeeded = false, failureDetail = failure.failure.detail),
                )
                lastFailure = failure
                if (index + 1 == variants.size) throw failure
            }
        }
        throw checkNotNull(lastFailure)
    }

    private data class CameraOpenRound(
        val transport: PtpTransport,
        val initialized: InitializedPtp,
        val session: OpenCameraSession,
        val function: NegotiatedGalleryFunction,
        val gallery: FujifilmPreparedGallerySession,
        val ptpFacts: CameraCompatibilityFacts,
        val ptpPlan: CameraConnectionPlan,
        val functionFacts: CameraCompatibilityFacts,
        val functionPlan: CameraConnectionPlan,
        val resources: List<FujifilmConnectionResource>,
    )

    private class CameraOpenRoundState {
        private val barriers = listOf(
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
        )
        private var index = 0

        fun require(barrier: CameraConnectionBarrier) {
            check(barriers[index] == barrier) {
                "round barrier $barrier cannot execute while ${barriers[index]} is pending"
            }
        }

        fun complete(barrier: CameraConnectionBarrier) {
            require(barrier)
            index += 1
        }
    }

    private suspend fun openCameraWithRetry(wifi: WifiBinding): CameraOpenRound {
        var lastFailure: CameraConnectionException? = null
        val policy = executionState.plan.retryPolicy
        for (round in 1..policy.cameraOpenMaxAttempts) {
            val roundResources = mutableListOf<FujifilmConnectionResource>()
            val roundState = CameraOpenRoundState()
            try {
                val transport = executeOnce(
                    CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
                    ptpInitStrategy = executionState.plan.ptpInitStrategy,
                    resource = { it },
                    committedResources = roundResources,
                ) { attempt ->
                    requireInputFence(wifi.fence, CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED)
                    engine.openPtpTransport(wifi, attempt)
                }
                roundState.complete(CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED)
                val initialized = initializePtpWithFallback(transport, roundResources, roundState)
                val ptpFacts = copyFacts(
                    successfulInit = CameraPtpInitEvidence(initialized.evidence.strategy, initialized.evidence.transport),
                    operationTransport = initialized.evidence.transport,
                )
                val ptpPlan = resolveProvisionalRevision(
                    executionState.plan,
                    ptpFacts,
                    CameraPlanRevisionCheckpoint.PTP_INIT,
                )
                val session = executeCameraOpenStage(
                    CameraConnectionBarrier.PTP_SESSION_OPENED,
                    ptpFacts,
                    ptpPlan,
                    roundState,
                    resource = { it },
                    committedResources = roundResources,
                ) {
                    requireInputFence(initialized.fence, CameraConnectionBarrier.PTP_SESSION_OPENED)
                    engine.openCameraSession(initialized, it)
                }
                val function = executeCameraOpenStage(
                    CameraConnectionBarrier.FUNCTION_NEGOTIATED,
                    ptpFacts,
                    ptpPlan,
                    roundState,
                    committedResources = roundResources,
                ) {
                    requireInputFence(session.fence, CameraConnectionBarrier.FUNCTION_NEGOTIATED)
                    engine.inspectGalleryFunction(session, it)
                }
                val requiredFunction = (function.evidence.outcome as? CameraNegotiationOutcome.Required)?.evidence
                val functionFacts = if (requiredFunction == null) ptpFacts else copyFacts(
                    successfulInit = ptpFacts.successfulInit,
                    operationTransport = ptpFacts.operationTransport,
                    functionEvidence = requiredFunction,
                )
                val functionPlan = if (requiredFunction == null) ptpPlan else resolveProvisionalRevision(
                    ptpPlan,
                    functionFacts,
                    CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION,
                )
                val gallery = executeCameraOpenStage(
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
                    functionFacts,
                    functionPlan,
                    roundState,
                    resource = { it.resource },
                    committedResources = roundResources,
                ) {
                    requireInputFence(function.fence, CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
                    engine.prepareGallerySession(function, it)
                }
                if (gallery.identity != expectedIdentity) {
                    throw failure(
                        CameraConnectionFailureKind.IDENTITY_MISMATCH,
                        CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                        "prepared session identity does not match connection attempt",
                    )
                }
                return CameraOpenRound(
                    transport,
                    initialized,
                    session,
                    function,
                    gallery,
                    ptpFacts,
                    ptpPlan,
                    functionFacts,
                    functionPlan,
                    roundResources.toList(),
                )
            } catch (cancelled: CancellationException) {
                try {
                    cleanupOwnedResources(roundResources, "PTP camera-open round $round cancelled")
                } catch (cleanupFailure: Throwable) {
                    cancelled.addSuppressed(cleanupFailure)
                    roundResources.distinctBy { it.resourceID }.forEach { resources += it }
                }
                throw cancelled
            } catch (failure: CameraConnectionException) {
                lastFailure = failure
                val retryable = failure.failure.kind == CameraConnectionFailureKind.PTP_TRANSPORT_FAILED ||
                    failure.failure.kind == CameraConnectionFailureKind.SESSION_NEGOTIATION_FAILED ||
                    failure.failure.kind == CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED ||
                    failure.isFallbackEligiblePtpInitRejection()
                val willRetry = !failure.hasPermanentNegotiationFailure() &&
                    failure.cause !is AttemptCleanupException &&
                    failure.cause?.suppressedExceptions?.isEmpty() != false &&
                    failure.failure.kind != CameraConnectionFailureKind.STALE_GENERATION &&
                    failure.failure.kind != CameraConnectionFailureKind.IDENTITY_MISMATCH &&
                    retryable && round < policy.cameraOpenMaxAttempts &&
                    policy.cameraOpenMode == CameraOpenRetryMode.COMPLETE_ROUNDS
                if (!willRetry) {
                    roundResources.distinctBy { it.resourceID }.forEach { resources += it }
                    throw failure
                }
                try {
                    cleanupOwnedResources(roundResources, "PTP camera-open round $round failed")
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    roundResources.distinctBy { it.resourceID }.forEach { resources += it }
                    throw failure
                }
                val delayMillis = policy.cameraOpenBackoffBaseMillis * round
                if (delayMillis > 0) kotlinx.coroutines.delay(delayMillis)
            }
        }
        throw checkNotNull(lastFailure)
    }

    private suspend fun cleanupOwnedResources(
        ownedResources: MutableList<FujifilmConnectionResource>,
        reason: String,
    ) {
        ownedResources.asReversed().distinctBy { it.physicalOwnerID }.forEach { resource ->
            withContext(NonCancellable) { engine.cleanup(listOf(resource), reason) }
            ownedResources.removeAll { it.physicalOwnerID == resource.physicalOwnerID }
        }
    }

    private suspend fun cleanupOwnedAttemptResources(
        ownedResources: MutableList<FujifilmConnectionResource>,
        attemptResources: List<FujifilmConnectionResource>,
        barrier: CameraConnectionBarrier,
        primary: Throwable,
    ) {
        val uniqueAttemptResources = attemptResources.distinctBy { it.physicalOwnerID }
        uniqueAttemptResources.forEach { resource ->
            if (ownedResources.none { it.physicalOwnerID == resource.physicalOwnerID }) ownedResources += resource
        }
        try {
            uniqueAttemptResources.forEach { resource ->
                withContext(NonCancellable) { engine.cleanup(listOf(resource), "${barrier.name} attempt failed") }
                ownedResources.removeAll { it.physicalOwnerID == resource.physicalOwnerID }
            }
        } catch (cleanupFailure: Throwable) {
            primary.addSuppressed(cleanupFailure)
        }
    }

    private fun CameraConnectionException.isFallbackEligiblePtpInitRejection(): Boolean =
        failure.kind == CameraConnectionFailureKind.PTP_INIT_REJECTED &&
            failure.barrier == CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED &&
            cause !is AttemptCleanupException &&
            cause?.suppressedExceptions?.isEmpty() != false &&
            (cause is FujifilmPtpInitWireException || cause?.cause is TimeoutCancellationException)

    private suspend fun <T : FujifilmAttemptBound> executeCameraOpenStage(
        barrier: CameraConnectionBarrier,
        facts: CameraCompatibilityFacts,
        plan: CameraConnectionPlan,
        roundState: CameraOpenRoundState,
        resource: (T) -> FujifilmConnectionResource? = { null },
        committedResources: MutableList<FujifilmConnectionResource>,
        operation: suspend (FujifilmConnectionAttempt) -> T,
    ): T {
        roundState.require(barrier)
        val maxAttempts = if (plan.retryPolicy.cameraOpenMode == CameraOpenRetryMode.COMPLETE_ROUNDS) {
            1
        } else {
            plan.retryPolicy.maxAttemptsFor(barrier)
        }
        var lastFailure: CameraConnectionException? = null
        for (attemptIndex in 0 until maxAttempts) {
            requireCurrent(barrier)
            val attempt = attempt(facts = facts, plan = plan)
            try {
                val result = withTimeout(plan.retryPolicy.attemptTimeoutMillis(barrier, timeoutPolicy.attemptTimeoutMillis)) {
                    operation(attempt)
                }
                resource(result)?.let { attempt.acquired(it) }
                requireFence(result.fence, barrier, plan.revision)
                requireCurrent(barrier)
                attempt.resources().distinctBy { it.resourceID }.forEach { committedResources += it }
                roundState.complete(barrier)
                return result
            } catch (timeout: TimeoutCancellationException) {
                val primary = FujifilmEngineAttemptException("${barrier.name} timed out", timeout, attempt.resources())
                cleanupOwnedAttemptResources(committedResources, attempt.resources(), barrier, primary)
                lastFailure = failure(failureKind(barrier), barrier, primary.message ?: "camera-open stage timed out", primary)
            } catch (cancelled: CancellationException) {
                cleanupOwnedAttemptResources(committedResources, attempt.resources(), barrier, cancelled)
                throw cancelled
            } catch (connection: CameraConnectionException) {
                cleanupOwnedAttemptResources(committedResources, attempt.resources(), barrier, connection)
                throw connection
            } catch (cause: Throwable) {
                val attemptFailure = cause as? FujifilmEngineAttemptException
                cleanupOwnedAttemptResources(
                    committedResources,
                    attempt.resources() + (attemptFailure?.partialResources ?: emptyList()),
                    barrier,
                    cause,
                )
                lastFailure = failure(failureKind(barrier), barrier, cause.message ?: "camera-open stage failed", cause)
            }
            if (lastFailure.hasPermanentNegotiationFailure() ||
                lastFailure.cause?.suppressedExceptions?.isEmpty() == false) throw lastFailure
            if (attemptIndex + 1 < maxAttempts && plan.retryPolicy.backoffMillis > 0) {
                kotlinx.coroutines.delay(plan.retryPolicy.backoffMillis)
            }
        }
        throw checkNotNull(lastFailure)
    }

    private suspend fun <T : FujifilmAttemptBound> executeOnce(
        barrier: CameraConnectionBarrier,
        ptpInitStrategy: PtpInitStrategyID,
        resource: (T) -> FujifilmConnectionResource? = { null },
        committedResources: MutableList<FujifilmConnectionResource> = resources,
        operation: suspend (FujifilmConnectionAttempt) -> T,
    ): T {
        requireCurrent(barrier)
        requireBarrierOrder(barrier)
        val attempt = attempt(ptpInitStrategy)
        try {
            val result = withTimeout(executionState.plan.retryPolicy.attemptTimeoutMillis(barrier, timeoutPolicy.attemptTimeoutMillis)) { operation(attempt) }
            resource(result)?.let { attempt.acquired(it) }
            requireFence(result.fence, barrier)
            requireCurrent(barrier)
            attempt.resources().distinctBy { it.resourceID }.forEach { committedResources += it }
            return result
        } catch (timeout: TimeoutCancellationException) {
            val timeoutFailure = FujifilmEngineAttemptException("${barrier.name} timed out", timeout, attempt.resources())
            cleanupOwnedAttemptResources(committedResources, timeoutFailure.partialResources, barrier, timeoutFailure)
            throw failure(failureKind(barrier), barrier, "${barrier.name} timed out", timeoutFailure)
        } catch (cancelled: CancellationException) {
            cleanupOwnedAttemptResources(committedResources, attempt.resources(), barrier, cancelled)
            throw cancelled
        } catch (connection: CameraConnectionException) {
            cleanupOwnedAttemptResources(committedResources, attempt.resources(), barrier, connection)
            throw connection
        } catch (cause: Throwable) {
            val attemptFailure = cause as? FujifilmEngineAttemptException
            val attemptResources = attempt.resources() + (attemptFailure?.partialResources ?: emptyList())
            cleanupOwnedAttemptResources(committedResources, attemptResources, barrier, cause)
            val primary = if (attemptFailure?.cause is CancellationException &&
                attemptFailure.cause !is TimeoutCancellationException
            ) attemptFailure.cause as CancellationException else cause
            if (primary is CancellationException) throw primary
            throw failure(failureKind(barrier), barrier, primary.message ?: "engine attempt failed", primary)
        }
    }

    private fun record(evidence: CameraConnectionEvidence) {
        executionState.complete(evidence.barrier, evidence)
        publishExecution()
    }

    private fun publishExecution() {
        val snapshot = executionState.snapshot()
        CameraConnectionBarrier.entries.forEach { barrier ->
            if (barrier in snapshot.completedBarriers && telemetryCompletedBarriers.add(barrier)) {
                telemetry.emitSafely(barrierEvent(CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED, barrier))
            }
        }
        snapshot.firstFailure?.let { failure ->
            if (!telemetryFailureEmitted) {
                telemetryFailureEmitted = true
                telemetry.emitSafely(
                    barrierEvent(
                        event = CameraRuntimeEvent.CONNECTION_BARRIER_FAILED,
                        barrier = failure.barrier,
                        outcome = CameraRuntimeOutcome.FAILED,
                        errorType = CameraRuntimeDiagnosticCode.of(failure.kind.name),
                    )
                )
            }
        }
        snapshot.currentBarrier?.takeIf { snapshot.firstFailure == null }?.let { barrier ->
            if (telemetryStartedBarriers.add(barrier)) {
                telemetry.emitSafely(barrierEvent(CameraRuntimeEvent.CONNECTION_BARRIER_STARTED, barrier))
            }
        }
        onExecutionChanged(snapshot)
    }

    private fun barrierEvent(
        event: CameraRuntimeEvent,
        barrier: CameraConnectionBarrier,
        outcome: CameraRuntimeOutcome = if (event == CameraRuntimeEvent.CONNECTION_BARRIER_STARTED) {
            CameraRuntimeOutcome.ACCEPTED
        } else {
            CameraRuntimeOutcome.SUCCESS
        },
        errorType: CameraRuntimeDiagnosticCode? = null,
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(expectedIdentity.sessionID.toString()),
            generation = expectedIdentity.generation,
            executionState = when {
                event == CameraRuntimeEvent.CONNECTION_BARRIER_FAILED -> CameraRuntimeExecutionState.FAILED
                barrier == CameraConnectionBarrier.PREPARED_CAMERA_SESSION &&
                    event == CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED ->
                    CameraRuntimeExecutionState.SESSION_PREPARED
                else -> CameraRuntimeExecutionState.CONNECTING
            },
        ),
        owner = CameraRuntimeOwner.CONNECTION_ORCHESTRATOR,
        evidence = CameraRuntimeLogEvidence(
            outcome = outcome,
            commandType = CameraRuntimeDiagnosticCode.of(barrier.name),
            errorType = errorType,
        ),
        correlations = CameraRuntimeCorrelationIDs(
            commandID = CameraRuntimeCorrelationID.of(
                "${expectedIdentity.sessionID}:${barrier.name}",
            ),
        ),
    )

    private suspend fun cleanupAttemptFailure(
        failure: Throwable,
        barrier: CameraConnectionBarrier,
        registeredResources: List<FujifilmConnectionResource>,
    ): Throwable {
        val attemptFailure = failure as? FujifilmEngineAttemptException
        cleanupAttemptResources(
            registeredResources + (attemptFailure?.partialResources ?: emptyList()),
            barrier,
            failure,
        )
        if (attemptFailure == null) return failure
        return if (attemptFailure.cause is CancellationException && attemptFailure.cause !is TimeoutCancellationException) {
            attemptFailure.cause as CancellationException
        } else {
            attemptFailure
        }
    }

    private suspend fun cleanupAttemptResources(
        attemptResources: List<FujifilmConnectionResource>,
        barrier: CameraConnectionBarrier,
        owner: Throwable? = null,
    ) {
        val uniqueResources = attemptResources.distinctBy { it.resourceID }
        if (uniqueResources.isEmpty()) return
        try {
            withContext(NonCancellable) {
                engine.cleanup(uniqueResources.asReversed(), "${barrier.name} attempt failed")
            }
        } catch (cleanupFailure: Throwable) {
            if (owner != null) throw AttemptCleanupException(owner, cleanupFailure)
            throw cleanupFailure
        }
    }

    private suspend fun cleanupAttemptResourcesPreservingPrimary(
        attemptResources: List<FujifilmConnectionResource>,
        barrier: CameraConnectionBarrier,
        primary: Throwable,
    ) {
        try {
            cleanupAttemptResources(attemptResources, barrier)
        } catch (cleanupFailure: Throwable) {
            primary.addSuppressed(cleanupFailure)
        }
    }

    private fun reviseAfterGatt(evidence: CameraConnectionEvidence.PairedOrReconnected) {
        val facts = copyFacts(
            compatibilityFamily = evidence.compatibilityFamily ?: executionState.facts.compatibilityFamily,
            modelName = evidence.modelName ?: executionState.facts.modelName,
            firmwareVersion = evidence.firmwareVersion ?: executionState.facts.firmwareVersion,
            advertisedServices = executionState.facts.advertisedServices + evidence.advertisedServices,
            discoveredServices = executionState.facts.discoveredServices + evidence.discoveredServices,
            discoveredCharacteristics = executionState.facts.discoveredCharacteristics + evidence.discoveredCharacteristics,
        )
        revise(CameraPlanRevisionCheckpoint.GATT_DISCOVERY, facts)
    }

    private fun revise(checkpoint: CameraPlanRevisionCheckpoint, facts: CameraCompatibilityFacts) {
        executionState.revisePlan(
            resolveProvisionalRevision(executionState.plan, facts, checkpoint),
            facts,
        )
        publishExecution()
    }

    private fun resolveProvisionalRevision(
        currentPlan: CameraConnectionPlan,
        facts: CameraCompatibilityFacts,
        checkpoint: CameraPlanRevisionCheckpoint,
    ): CameraConnectionPlan {
        val decision = CameraConnectionPlanResolver.resolve(facts, registry)
        if (decision.plan.supportStatus == CameraSupportStatus.UNSUPPORTED) {
            throw failure(
                CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY,
                executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                "compatibility became unsupported at $checkpoint",
            )
        }
        return decision.plan.copy(
            id = currentPlan.id,
            revision = currentPlan.revision + 1,
            revisionCheckpoint = checkpoint,
            revisionReason = "resolver checkpoint $checkpoint",
            // A later checkpoint may add higher-confidence facts, but it must
            // not replace a strategy whose wire mutation already ran. GATT is
            // intentionally the last point at which activation may change;
            // PTP/function revisions only resolve the remaining stages.
            pairingStrategy = currentPlan.pairingStrategy,
            activationStrategy = if (checkpoint == CameraPlanRevisionCheckpoint.GATT_DISCOVERY) {
                decision.plan.activationStrategy
            } else {
                currentPlan.activationStrategy
            },
            // The PTP INIT wire strategy is already selected/executed by the
            // time the PTP checkpoint is resolved. Typed INIT facts may still
            // select catalog behavior, but must not rewrite the completed
            // INIT strategy itself.
            ptpInitStrategy = currentPlan.ptpInitStrategy,
            negotiationStrategy = if (checkpoint == CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION) {
                currentPlan.negotiationStrategy
            } else {
                decision.plan.negotiationStrategy
            },
        )
    }

    private fun copyFacts(
        pairingAuthorization: CameraPairingAuthorizationFact? = executionState.facts.pairingAuthorization,
        compatibilityFamily: CameraCompatibilityFamily? = executionState.facts.compatibilityFamily,
        modelName: String? = executionState.facts.modelName,
        firmwareVersion: String? = executionState.facts.firmwareVersion,
        advertisedServices: Set<UUID> = executionState.facts.advertisedServices,
        discoveredServices: Set<UUID> = executionState.facts.discoveredServices,
        discoveredCharacteristics: Set<UUID> = executionState.facts.discoveredCharacteristics,
        successfulInit: CameraPtpInitEvidence? = executionState.facts.successfulInit,
        operationTransport: CameraPtpTransport? = executionState.facts.operationTransport,
        functionEvidence: CameraFunctionEvidence? = executionState.facts.functionEvidence,
    ) = CameraCompatibilityFacts(
        bootstrap = false,
        pairingAuthorization = pairingAuthorization,
        compatibilityFamily = compatibilityFamily,
        modelName = modelName,
        firmwareVersion = firmwareVersion,
        advertisedServices = advertisedServices,
        discoveredServices = discoveredServices,
        discoveredCharacteristics = discoveredCharacteristics,
        successfulInit = successfulInit,
        operationTransport = operationTransport,
        functionEvidence = functionEvidence,
    )

    private fun attempt(
        ptpInitStrategy: PtpInitStrategyID = executionState.plan.ptpInitStrategy,
        facts: CameraCompatibilityFacts = executionState.facts,
        plan: CameraConnectionPlan = executionState.plan,
        bleEndpointStrategy: BleEndpointStrategyID = plan.bleEndpointStrategies.firstOrNull()
            ?: error("connection plan has no BLE endpoint strategy"),
    ) = FujifilmConnectionAttempt(expectedIdentity, facts, plan, ptpInitStrategy, bleEndpointStrategy)

    private fun requireCurrent(barrier: CameraConnectionBarrier) {
        if (!isCurrent()) {
            throw failure(CameraConnectionFailureKind.STALE_GENERATION, barrier, "connection generation is stale")
        }
    }

    private fun requireBarrierOrder(barrier: CameraConnectionBarrier) {
        if (barrier == executionState.currentBarrier) return
        if (barrier == CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED &&
            executionState.currentBarrier == CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED
        ) return
        error("barrier $barrier cannot execute while ${executionState.currentBarrier} is pending")
    }

    private fun requireFence(
        fence: FujifilmAttemptFence,
        barrier: CameraConnectionBarrier,
        expectedPlanRevision: Int = executionState.plan.revision,
    ) {
        if (fence.connectionSessionID != expectedIdentity.sessionID) {
            throw failure(CameraConnectionFailureKind.IDENTITY_MISMATCH, barrier, "engine handle belongs to another session")
        }
        if (fence.generation != expectedIdentity.generation || fence.planRevision != expectedPlanRevision) {
            throw failure(CameraConnectionFailureKind.STALE_GENERATION, barrier, "engine handle fence is stale")
        }
    }

    private fun requireInputFence(fence: FujifilmAttemptFence, barrier: CameraConnectionBarrier) {
        try {
            fence.requireInputFor(expectedIdentity)
        } catch (invalid: FujifilmInputFenceException) {
            val kind = when (invalid.kind) {
                FujifilmInputFenceFailureKind.FOREIGN_SESSION -> CameraConnectionFailureKind.IDENTITY_MISMATCH
                FujifilmInputFenceFailureKind.STALE_GENERATION -> CameraConnectionFailureKind.STALE_GENERATION
            }
            throw failure(kind, barrier, invalid.message ?: "invalid input handle fence", invalid)
        }
    }

    private suspend fun cleanupAfterFailure(reason: String) = withContext(NonCancellable) {
        try {
            cleanupOnce(reason)
        } catch (cleanupFailure: Throwable) {
            executionState.recordFailure(
                CameraConnectionFailure(
                    CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
                    executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                    cleanupFailure.message ?: "cleanup incomplete",
                ),
            )
            publishExecution()
        }
    }

    private suspend fun cleanupOnce(reason: String) {
        cleanupOwner.close(reason)
    }

    private fun failureKind(barrier: CameraConnectionBarrier): CameraConnectionFailureKind = when (barrier) {
        CameraConnectionBarrier.DISCOVERING,
        -> CameraConnectionFailureKind.BLE_DISCOVERY_FAILED
        CameraConnectionBarrier.IDENTITY_RESOLVED -> CameraConnectionFailureKind.IDENTITY_MISMATCH
        CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> CameraConnectionFailureKind.BLE_CONNECTION_FAILED
        CameraConnectionBarrier.TRANSFER_AUTHORIZED -> CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING
        CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY -> CameraConnectionFailureKind.CAMERA_ACCESS_POINT_TIMEOUT
        CameraConnectionBarrier.WIFI_BOUND -> CameraConnectionFailureKind.WIFI_BINDING_FAILED
        CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED -> CameraConnectionFailureKind.PTP_TRANSPORT_FAILED
        CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED -> CameraConnectionFailureKind.PTP_INIT_REJECTED
        CameraConnectionBarrier.PTP_SESSION_OPENED -> CameraConnectionFailureKind.PTP_TRANSPORT_FAILED
        CameraConnectionBarrier.FUNCTION_NEGOTIATED -> CameraConnectionFailureKind.SESSION_NEGOTIATION_FAILED
        CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
        CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
        -> CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED
    }

    private fun failure(
        kind: CameraConnectionFailureKind,
        barrier: CameraConnectionBarrier,
        detail: String,
        cause: Throwable? = null,
    ) = CameraConnectionException(CameraConnectionFailure(kind, barrier, detail), cause)
}
