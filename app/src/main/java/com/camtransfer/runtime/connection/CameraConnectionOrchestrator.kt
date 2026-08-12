package com.camtransfer.runtime.connection

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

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
    private var cleanupStarted = false

    val executionState: CameraConnectionExecutionState

    init {
        require(expectedCameraID.isNotBlank()) { "expected camera ID must not be blank" }
        val initialDecision = CameraConnectionPlanResolver.resolve(initialFacts, registry)
        require(initialDecision.plan.supportStatus != CameraSupportStatus.UNSUPPORTED) {
            "initial compatibility facts are unsupported"
        }
        executionState = CameraConnectionExecutionState.new(
            connectionSessionID,
            generation,
            initialFacts,
            initialDecision.plan,
        )
    }

    suspend fun connect(): PreparedCameraSession {
        try {
            record(execute(CameraConnectionBarrier.DISCOVERING) { engine.discover(attempt()) })
            val identity = execute(CameraConnectionBarrier.IDENTITY_RESOLVED) { engine.resolveIdentity(attempt()) }
            requireCurrent(CameraConnectionBarrier.IDENTITY_RESOLVED)
            if (identity.evidence.cameraID != expectedCameraID) {
                throw failure(
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionBarrier.IDENTITY_RESOLVED,
                    "expected $expectedCameraID but resolved ${identity.evidence.cameraID}",
                )
            }
            record(identity)

            val paired = execute(CameraConnectionBarrier.PAIRED_OR_RECONNECTED) { engine.reconnectOrPair(attempt()) }
            record(paired)
            reviseAfterGatt(paired.evidence)

            record(execute(CameraConnectionBarrier.TRANSFER_AUTHORIZED) { engine.authorizeTransfer(attempt()) })
            record(execute(CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY) { engine.activateWirelessGallery(attempt()) })
            record(execute(CameraConnectionBarrier.WIFI_BOUND) { engine.joinCameraWifi(attempt()) })
            record(execute(CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED) { engine.openPtpTransport(attempt()) })

            val initialized = execute(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED) { engine.initializePtp(attempt()) }
            record(initialized)
            reviseAfterPtpInit(initialized.evidence)

            record(execute(CameraConnectionBarrier.PTP_SESSION_OPENED) { engine.openCameraSession(attempt()) })
            val function = execute(CameraConnectionBarrier.FUNCTION_NEGOTIATED) { engine.inspectGalleryFunction(attempt()) }
            record(function)
            reviseAfterFunction(function.evidence)

            val gallery = executePrepared { engine.prepareGallerySession(attempt()) }
            resources += gallery.resource
            requireCurrent(CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
            executionState.complete(CameraConnectionBarrier.GALLERY_SESSION_PREPARED, gallery.evidence)
            if (gallery.identity != expectedIdentity) {
                throw failure(
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                    "prepared session identity does not match connection attempt",
                )
            }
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
        } catch (timeout: TimeoutCancellationException) {
            val terminal = failure(
                CameraConnectionFailureKind.TIMEOUT,
                executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
                "connection attempt timed out",
                timeout,
            )
            executionState.recordFailure(terminal.failure)
            cleanupAfterFailure("timeout")
            throw terminal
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
            val barrier = executionState.currentBarrier ?: CameraConnectionBarrier.PREPARED_CAMERA_SESSION
            val terminal = failure(failureKind(barrier), barrier, cause.message ?: "connection failed", cause)
            executionState.recordFailure(terminal.failure)
            cleanupAfterFailure(terminal.failure.detail)
            throw terminal
        }
    }

    private suspend fun <E : CameraConnectionEvidence> execute(
        barrier: CameraConnectionBarrier,
        operation: suspend () -> FujifilmEngineStep<E>,
    ): FujifilmEngineStep<E> {
        var lastFailure: Throwable? = null
        repeat(executionState.plan.retryPolicy.maxAttempts) { attemptIndex ->
            requireCurrent(barrier)
            try {
                val result = withTimeout(timeoutPolicy.attemptTimeoutMillis) { operation() }
                result.resource?.let { resources += it }
                requireCurrent(barrier)
                return result
            } catch (timeout: TimeoutCancellationException) {
                lastFailure = timeout
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (connection: CameraConnectionException) {
                throw connection
            } catch (failure: Throwable) {
                lastFailure = failure
            }
            if (attemptIndex + 1 < executionState.plan.retryPolicy.maxAttempts &&
                executionState.plan.retryPolicy.backoffMillis > 0
            ) {
                kotlinx.coroutines.delay(executionState.plan.retryPolicy.backoffMillis)
            }
        }
        val cause = lastFailure ?: error("attempt failed without cause")
        if (cause is TimeoutCancellationException) throw cause
        throw failure(failureKind(barrier), barrier, cause.message ?: "engine attempt failed", cause)
    }

    private suspend fun executePrepared(
        operation: suspend () -> FujifilmPreparedGallerySession,
    ): FujifilmPreparedGallerySession {
        var lastFailure: Throwable? = null
        repeat(executionState.plan.retryPolicy.maxAttempts) {
            requireCurrent(CameraConnectionBarrier.GALLERY_SESSION_PREPARED)
            try {
                return withTimeout(timeoutPolicy.attemptTimeoutMillis) { operation() }
            } catch (timeout: TimeoutCancellationException) {
                lastFailure = timeout
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                lastFailure = failure
            }
        }
        val cause = lastFailure ?: error("gallery preparation failed without cause")
        if (cause is TimeoutCancellationException) throw cause
        throw failure(
            CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            cause.message ?: "gallery preparation failed",
            cause,
        )
    }

    private fun <E : CameraConnectionEvidence> record(step: FujifilmEngineStep<E>) {
        executionState.complete(step.evidence.barrier, step.evidence)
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
        val function = (evidence.outcome as? CameraNegotiationOutcome.Required)?.evidence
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

    private fun attempt() = FujifilmConnectionAttempt(expectedIdentity, executionState.facts, executionState.plan)

    private fun requireCurrent(barrier: CameraConnectionBarrier) {
        if (!isCurrent()) {
            throw failure(CameraConnectionFailureKind.STALE_GENERATION, barrier, "connection generation is stale")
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
        if (cleanupStarted) return
        cleanupStarted = true
        engine.cleanup(resources.asReversed(), reason)
    }

    private fun failureKind(barrier: CameraConnectionBarrier): CameraConnectionFailureKind = when (barrier) {
        CameraConnectionBarrier.DISCOVERING,
        CameraConnectionBarrier.IDENTITY_RESOLVED,
        -> CameraConnectionFailureKind.IDENTITY_MISMATCH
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
