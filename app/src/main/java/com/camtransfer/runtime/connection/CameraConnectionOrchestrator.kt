package com.camtransfer.runtime.connection

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.camtransfer.protocol.CameraVendorPtpInitPolicy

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
            val discovered = execute(CameraConnectionBarrier.DISCOVERING) { engine.discover(it) }
            record(discovered.evidence)
            val identity = execute(CameraConnectionBarrier.IDENTITY_RESOLVED) {
                requireInputFence(discovered.fence, CameraConnectionBarrier.IDENTITY_RESOLVED)
                engine.resolveIdentity(discovered, it)
            }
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

            val paired = execute(
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                resource = { it },
            ) {
                requireInputFence(identity.fence, CameraConnectionBarrier.PAIRED_OR_RECONNECTED)
                engine.reconnectOrPair(identity, it)
            }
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
            val (transport, initialized) = openCameraWithRetry(wifi)
            record(transport.evidence)
            record(initialized.evidence)
            reviseAfterPtpInit(initialized.evidence)

            val session = execute(CameraConnectionBarrier.PTP_SESSION_OPENED, resource = { it }) {
                requireInputFence(initialized.fence, CameraConnectionBarrier.PTP_SESSION_OPENED)
                engine.openCameraSession(initialized, it)
            }
            record(session.evidence)
            val function = execute(CameraConnectionBarrier.FUNCTION_NEGOTIATED) {
                requireInputFence(session.fence, CameraConnectionBarrier.FUNCTION_NEGOTIATED)
                engine.inspectGalleryFunction(session, it)
            }
            record(function.evidence)
            reviseAfterFunction(function.evidence)

            val gallery = executePrepared {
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
            executionState.complete(CameraConnectionBarrier.GALLERY_SESSION_PREPARED, gallery.evidence)
            executionState.complete(
                CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                CameraConnectionEvidence.PreparedCameraSession(
                    executionState.plan.revision,
                    executionState.plan.matchedRuleId ?: error("matched rule required"),
                    gallery.identity.sessionID.toString(),
                ),
            )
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
            cleanupAfterFailure("cancelled")
            throw cancelled
        } catch (connection: CameraConnectionException) {
            executionState.recordFailure(connection.failure)
            cleanupAfterFailure(connection.failure.detail)
            throw connection
        } catch (cause: Throwable) {
            val barrier = (cause as? CameraConnectionException)?.failure?.barrier
                ?: executionState.currentBarrier
                ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION
            val terminal = failure(failureKind(barrier), barrier, cause.message ?: "connection failed", cause)
            executionState.recordFailure(terminal.failure)
            cleanupAfterFailure(terminal.failure.detail)
            throw terminal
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

    private suspend fun executePrepared(
        operation: suspend (FujifilmConnectionAttempt) -> FujifilmPreparedGallerySession,
    ): FujifilmPreparedGallerySession {
        var lastFailure: Throwable? = null
        for (attemptIndex in 0 until executionState.plan.retryPolicy.maxAttempts) {
            requireCurrent(CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
            val attempt = attempt()
            try {
                val result = withTimeout(timeoutPolicy.attemptTimeoutMillis) { operation(attempt) }
                attempt.acquired(result.resource)
                requireFence(result.fence, CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
                requireCurrent(CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
                attempt.resources().distinctBy { it.resourceID }.forEach { resources += it }
                return result
            } catch (timeout: TimeoutCancellationException) {
                val timeoutFailure = FujifilmEngineAttemptException(
                    "GALLERY_SESSION_PREPARED timed out",
                    timeout,
                    attempt.resources(),
                )
                cleanupAttemptResources(
                    timeoutFailure.partialResources,
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
                    timeoutFailure,
                )
                lastFailure = timeoutFailure
            } catch (cancelled: CancellationException) {
                cleanupAttemptResourcesPreservingPrimary(
                    attempt.resources(),
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
                    cancelled,
                )
                throw cancelled
            } catch (connection: CameraConnectionException) {
                cleanupAttemptResourcesPreservingPrimary(
                    attempt.resources(),
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
                    connection,
                )
                throw connection
            } catch (failure: Throwable) {
                lastFailure = cleanupAttemptFailure(
                    failure,
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
                    attempt.resources(),
                )
                if (lastFailure is CancellationException) throw lastFailure
                if (lastFailure is AttemptCleanupException) break
            }
            if (attemptIndex + 1 < executionState.plan.retryPolicy.maxAttempts &&
                executionState.plan.retryPolicy.backoffMillis > 0
            ) {
                kotlinx.coroutines.delay(executionState.plan.retryPolicy.backoffMillis)
            }
        }
        val attemptCleanupFailure = lastFailure as? AttemptCleanupException
        val primaryCause = attemptCleanupFailure?.primary
            ?: lastFailure
            ?: error("gallery preparation failed without cause")
        val timedOut = primaryCause is TimeoutCancellationException || primaryCause.cause is TimeoutCancellationException
        throw failure(
            CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            if (timedOut) "GALLERY_SESSION_PREPARED timed out" else primaryCause.message ?: "gallery preparation failed",
            attemptCleanupFailure ?: primaryCause,
        )
    }

    private suspend fun initializePtpWithFallback(transport: PtpTransport): InitializedPtp {
        val variants = CameraVendorPtpInitPolicy.sequenceForStrategy(executionState.plan.ptpInitStrategy.value)
        var lastFailure: CameraConnectionException? = null
        variants.forEachIndexed { index, (strategyID, _) ->
            try {
                val initialized = executeOnce(
                    CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
                    ptpInitStrategy = PtpInitStrategyID(strategyID),
                ) { attempt ->
                    requireInputFence(transport.fence, CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED)
                    engine.initializePtp(transport, attempt)
                }
                executionState.recordPtpInitAttempt(CameraPtpInitAttempt(initialized.evidence.strategy, succeeded = true))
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

    private suspend fun openCameraWithRetry(wifi: WifiBinding): Pair<PtpTransport, InitializedPtp> {
        var lastFailure: CameraConnectionException? = null
        val policy = executionState.plan.retryPolicy
        for (round in 1..policy.cameraOpenMaxAttempts) {
            var transport: PtpTransport? = null
            try {
                transport = executeOnce(
                    CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
                    ptpInitStrategy = executionState.plan.ptpInitStrategy,
                    resource = { it },
                ) { attempt ->
                    requireInputFence(wifi.fence, CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED)
                    engine.openPtpTransport(wifi, attempt)
                }
                return transport to initializePtpWithFallback(transport)
            } catch (failure: CameraConnectionException) {
                if (failure.cause is AttemptCleanupException) throw failure
                if (failure.failure.kind == CameraConnectionFailureKind.STALE_GENERATION ||
                    failure.failure.kind == CameraConnectionFailureKind.IDENTITY_MISMATCH
                ) throw failure
                lastFailure = failure
                val retryable = failure.failure.kind == CameraConnectionFailureKind.PTP_TRANSPORT_FAILED ||
                    failure.isFallbackEligiblePtpInitRejection()
                if (!retryable || round == policy.cameraOpenMaxAttempts ||
                    policy.cameraOpenMode != CameraOpenRetryMode.COMPLETE_ROUNDS
                ) throw failure
                transport?.let {
                    try {
                        cleanupCommittedResourceForRetry(it, "PTP camera-open round $round failed")
                    } catch (cleanupFailure: Throwable) {
                        failure.addSuppressed(cleanupFailure)
                        throw failure
                    }
                }
                val delayMillis = policy.cameraOpenBackoffBaseMillis * round
                if (delayMillis > 0) kotlinx.coroutines.delay(delayMillis)
            }
        }
        throw checkNotNull(lastFailure)
    }

    private suspend fun cleanupCommittedResourceForRetry(resource: FujifilmConnectionResource, reason: String) {
        withContext(NonCancellable) { engine.cleanup(listOf(resource), reason) }
        resources.removeAll { it.physicalOwnerID == resource.physicalOwnerID }
    }

    private fun CameraConnectionException.isFallbackEligiblePtpInitRejection(): Boolean =
        failure.kind == CameraConnectionFailureKind.PTP_INIT_REJECTED &&
            failure.barrier == CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED &&
            cause !is AttemptCleanupException &&
            (cause is FujifilmPtpInitWireException || cause?.cause is TimeoutCancellationException)

    private suspend fun <T : FujifilmAttemptBound> executeOnce(
        barrier: CameraConnectionBarrier,
        ptpInitStrategy: PtpInitStrategyID,
        resource: (T) -> FujifilmConnectionResource? = { null },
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
            attempt.resources().distinctBy { it.resourceID }.forEach { resources += it }
            return result
        } catch (timeout: TimeoutCancellationException) {
            val timeoutFailure = FujifilmEngineAttemptException("${barrier.name} timed out", timeout, attempt.resources())
            cleanupAttemptResources(timeoutFailure.partialResources, barrier, timeoutFailure)
            throw failure(failureKind(barrier), barrier, "${barrier.name} timed out", timeoutFailure)
        } catch (cancelled: CancellationException) {
            cleanupAttemptResourcesPreservingPrimary(attempt.resources(), barrier, cancelled)
            throw cancelled
        } catch (connection: CameraConnectionException) {
            cleanupAttemptResourcesPreservingPrimary(attempt.resources(), barrier, connection)
            throw connection
        } catch (cause: Throwable) {
            val cleaned = cleanupAttemptFailure(cause, barrier, attempt.resources())
            throw failure(failureKind(barrier), barrier, cleaned.message ?: "engine attempt failed", cleaned)
        }
    }

    private fun record(evidence: CameraConnectionEvidence) {
        executionState.complete(evidence.barrier, evidence)
    }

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
            discoveredServices = executionState.facts.discoveredServices + evidence.discoveredServices,
            discoveredCharacteristics = executionState.facts.discoveredCharacteristics + evidence.discoveredCharacteristics,
        )
        revise(CameraPlanRevisionCheckpoint.GATT_DISCOVERY, facts)
    }

    private fun reviseAfterPtpInit(evidence: CameraConnectionEvidence.PtpInitAcknowledged) {
        revise(
            CameraPlanRevisionCheckpoint.PTP_INIT,
            copyFacts(
                successfulInit = CameraPtpInitEvidence(evidence.strategy, evidence.transport),
                operationTransport = evidence.transport,
            ),
        )
    }

    private fun reviseAfterFunction(evidence: CameraConnectionEvidence.FunctionNegotiated) {
        val function = (evidence.outcome as? CameraNegotiationOutcome.Required)?.evidence ?: return
        revise(CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION, copyFacts(functionEvidence = function))
    }

    private fun revise(checkpoint: CameraPlanRevisionCheckpoint, facts: CameraCompatibilityFacts) {
        val decision = CameraConnectionPlanResolver.resolve(facts, registry)
        if (decision.plan.supportStatus == CameraSupportStatus.UNSUPPORTED) {
            throw failure(
                CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY,
                executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                "compatibility became unsupported at $checkpoint",
            )
        }
        val selected = decision.plan
        executionState.revisePlan(
            selected.copy(
                id = executionState.plan.id,
                revision = executionState.plan.revision + 1,
                revisionCheckpoint = checkpoint,
                revisionReason = "resolver checkpoint $checkpoint",
            ),
            facts,
        )
    }

    private fun copyFacts(
        discoveredServices: Set<UUID> = executionState.facts.discoveredServices,
        discoveredCharacteristics: Set<UUID> = executionState.facts.discoveredCharacteristics,
        successfulInit: CameraPtpInitEvidence? = executionState.facts.successfulInit,
        operationTransport: CameraPtpTransport? = executionState.facts.operationTransport,
        functionEvidence: CameraFunctionEvidence? = executionState.facts.functionEvidence,
    ) = CameraCompatibilityFacts(
        compatibilityFamily = executionState.facts.compatibilityFamily,
        modelName = executionState.facts.modelName,
        firmwareVersion = executionState.facts.firmwareVersion,
        advertisedServices = executionState.facts.advertisedServices,
        discoveredServices = discoveredServices,
        discoveredCharacteristics = discoveredCharacteristics,
        successfulInit = successfulInit,
        operationTransport = operationTransport,
        functionEvidence = functionEvidence,
    )

    private fun attempt(ptpInitStrategy: PtpInitStrategyID = executionState.plan.ptpInitStrategy) =
        FujifilmConnectionAttempt(expectedIdentity, executionState.facts, executionState.plan, ptpInitStrategy)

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

    private fun requireFence(fence: FujifilmAttemptFence, barrier: CameraConnectionBarrier) {
        if (fence.connectionSessionID != expectedIdentity.sessionID) {
            throw failure(CameraConnectionFailureKind.IDENTITY_MISMATCH, barrier, "engine handle belongs to another session")
        }
        if (fence.generation != expectedIdentity.generation || fence.planRevision != executionState.plan.revision) {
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
        }
    }

    private suspend fun cleanupOnce(reason: String) {
        cleanupOwner.close(reason)
    }

    private fun failureKind(barrier: CameraConnectionBarrier): CameraConnectionFailureKind = when (barrier) {
        CameraConnectionBarrier.DISCOVERING,
        -> CameraConnectionFailureKind.PTP_TRANSPORT_FAILED
        CameraConnectionBarrier.IDENTITY_RESOLVED -> CameraConnectionFailureKind.IDENTITY_MISMATCH
        CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> CameraConnectionFailureKind.PAIRING_REJECTED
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
