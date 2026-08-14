package com.camtransfer.runtime.connection

import java.util.UUID
import java.util.Collections
import com.camtransfer.protocol.CameraVendorPtpInitPolicy

data class CameraPtpInitAttempt(
    val strategy: PtpInitStrategyID,
    val succeeded: Boolean,
    val failureDetail: String? = null,
) {
    init {
        require(succeeded || !failureDetail.isNullOrBlank()) { "failed PTP INIT attempt needs a detail" }
    }
}

data class CameraBleEndpointAttempt(
    val strategy: BleEndpointStrategyID,
    val succeeded: Boolean,
    val failureDetail: String? = null,
) {
    init {
        require(succeeded || !failureDetail.isNullOrBlank()) { "failed BLE endpoint attempt needs a detail" }
    }
}

data class CameraPlanRevisionRecord(
    val previousRevision: Int,
    val newRevision: Int,
    val checkpoint: CameraPlanRevisionCheckpoint,
    val reason: String,
    val matchedRuleId: String,
    val previousStrategies: CameraConnectionStrategies,
    val newStrategies: CameraConnectionStrategies,
)

class CameraConnectionExecutionSnapshot(
    val connectionSessionID: UUID,
    val generation: Long,
    val planID: String,
    val planRevision: Int,
    revisionHistory: List<CameraPlanRevisionRecord>,
    val matchedRuleID: String?,
    completedBarriers: Set<CameraConnectionBarrier>,
    evidence: Map<CameraConnectionBarrier, CameraConnectionEvidence>,
    val currentBarrier: CameraConnectionBarrier?,
    val firstFailure: CameraConnectionFailure?,
) {
    val revisionHistory: List<CameraPlanRevisionRecord> =
        Collections.unmodifiableList(revisionHistory.map { it.immutableCopy() })
    val completedBarriers: Set<CameraConnectionBarrier> =
        Collections.unmodifiableSet(completedBarriers.toSet())
    val evidence: Map<CameraConnectionBarrier, CameraConnectionEvidence> =
        Collections.unmodifiableMap(evidence.toMap())

    init {
        require(generation > 0) { "generation must be positive" }
        require(planID.isNotBlank()) { "plan ID must not be blank" }
        require(planRevision > 0) { "plan revision must be positive" }
    }

    fun copy(
        connectionSessionID: UUID = this.connectionSessionID,
        generation: Long = this.generation,
        planID: String = this.planID,
        planRevision: Int = this.planRevision,
        revisionHistory: List<CameraPlanRevisionRecord> = this.revisionHistory,
        matchedRuleID: String? = this.matchedRuleID,
        completedBarriers: Set<CameraConnectionBarrier> = this.completedBarriers,
        evidence: Map<CameraConnectionBarrier, CameraConnectionEvidence> = this.evidence,
        currentBarrier: CameraConnectionBarrier? = this.currentBarrier,
        firstFailure: CameraConnectionFailure? = this.firstFailure,
    ) = CameraConnectionExecutionSnapshot(
        connectionSessionID,
        generation,
        planID,
        planRevision,
        revisionHistory,
        matchedRuleID,
        completedBarriers,
        evidence,
        currentBarrier,
        firstFailure,
    )

    override fun equals(other: Any?): Boolean = other is CameraConnectionExecutionSnapshot &&
        connectionSessionID == other.connectionSessionID &&
        generation == other.generation &&
        planID == other.planID &&
        planRevision == other.planRevision &&
        revisionHistory == other.revisionHistory &&
        matchedRuleID == other.matchedRuleID &&
        completedBarriers == other.completedBarriers &&
        evidence == other.evidence &&
        currentBarrier == other.currentBarrier &&
        firstFailure == other.firstFailure

    override fun hashCode(): Int {
        var result = connectionSessionID.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + planID.hashCode()
        result = 31 * result + planRevision
        result = 31 * result + revisionHistory.hashCode()
        result = 31 * result + (matchedRuleID?.hashCode() ?: 0)
        result = 31 * result + completedBarriers.hashCode()
        result = 31 * result + evidence.hashCode()
        result = 31 * result + (currentBarrier?.hashCode() ?: 0)
        result = 31 * result + (firstFailure?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "CameraConnectionExecutionSnapshot(connectionSessionID=$connectionSessionID, generation=$generation, " +
            "planID=$planID, planRevision=$planRevision, revisionHistory=$revisionHistory, " +
            "matchedRuleID=$matchedRuleID, completedBarriers=$completedBarriers, evidence=$evidence, " +
            "currentBarrier=$currentBarrier, firstFailure=$firstFailure)"
}

private fun CameraPlanRevisionRecord.immutableCopy() = copy(
    previousStrategies = previousStrategies.immutableCopy(),
    newStrategies = newStrategies.immutableCopy(),
)

private fun CameraConnectionStrategies.immutableCopy() = copy(
    retryPolicy = retryPolicy.copy(
        attemptTimeoutMillisByBarrier = Collections.unmodifiableMap(
            retryPolicy.attemptTimeoutMillisByBarrier.toMap(),
        ),
    ),
    bleEndpointStrategies = Collections.unmodifiableList(bleEndpointStrategies.toList()),
)

class CameraConnectionExecutionState private constructor(
    val connectionSessionID: UUID,
    val generation: Long,
    facts: CameraCompatibilityFacts,
    plan: CameraConnectionPlan,
) {
    private val completed = linkedSetOf<CameraConnectionBarrier>()
    private val evidenceByBarrier = linkedMapOf<CameraConnectionBarrier, CameraConnectionEvidence>()
    private val revisions = mutableListOf<CameraPlanRevisionRecord>()
    private val initAttempts = mutableListOf<CameraPtpInitAttempt>()
    private val endpointAttempts = mutableListOf<CameraBleEndpointAttempt>()

    var plan: CameraConnectionPlan = plan
        private set
    var facts: CameraCompatibilityFacts = facts
        private set
    val completedBarriers: Set<CameraConnectionBarrier>
        get() = completed.toSet()
    val evidence: Map<CameraConnectionBarrier, CameraConnectionEvidence>
        get() = evidenceByBarrier.toMap()
    var currentBarrier: CameraConnectionBarrier? = CameraConnectionBarrier.entries.first()
        private set
    var firstFailure: CameraConnectionFailure? = null
        private set
    val revisionHistory: List<CameraPlanRevisionRecord>
        get() = revisions.toList()
    val ptpInitAttempts: List<CameraPtpInitAttempt>
        get() = initAttempts.toList()
    val bleEndpointAttempts: List<CameraBleEndpointAttempt>
        get() = endpointAttempts.toList()

    fun recordBleEndpointAttempt(attempt: CameraBleEndpointAttempt) {
        check(firstFailure == null) { "failed connection state is terminal" }
        require(currentBarrier == CameraConnectionBarrier.DISCOVERING) {
            "BLE endpoint attempts are only valid before discovery completes"
        }
        require(attempt.strategy in plan.bleEndpointStrategies) {
            "BLE endpoint attempt is not allowed by the current plan"
        }
        endpointAttempts += attempt
    }

    fun recordPtpInitAttempt(attempt: CameraPtpInitAttempt) {
        check(firstFailure == null) { "failed connection state is terminal" }
        require(currentBarrier == CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED ||
            currentBarrier == CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED) {
            "PTP INIT attempts are only valid at the PTP INIT barrier"
        }
        require(allowedPtpInitStrategies(plan.ptpInitStrategy).contains(attempt.strategy)) {
            "PTP INIT attempt is not allowed by the current plan"
        }
        initAttempts += attempt
    }

    fun complete(barrier: CameraConnectionBarrier, barrierEvidence: CameraConnectionEvidence) {
        check(firstFailure == null) { "failed connection state is terminal" }
        require(barrier == currentBarrier) { "barriers must complete in strict order" }
        require(barrier !in completed) { "completed barriers must not be replayed" }
        require(barrierEvidence.barrier == barrier) { "evidence must match completed barrier" }
        require(barrierEvidence.planRevision == plan.revision) { "evidence plan revision must match current plan" }
        require(barrierEvidence.ruleId.isNotBlank()) { "evidence rule id must not be blank" }
        when (barrierEvidence) {
            is CameraConnectionEvidence.PtpInitAcknowledged -> require(
                allowedPtpInitStrategies(plan.ptpInitStrategy).contains(barrierEvidence.strategy),
            ) { "PTP INIT evidence strategy must match current plan" }
            is CameraConnectionEvidence.FunctionNegotiated -> {
                require(barrierEvidence.strategy == plan.negotiationStrategy) {
                    "negotiation evidence strategy must match current plan"
                }
                val outcome = barrierEvidence.outcome
                if (outcome is CameraNegotiationOutcome.NotRequired) {
                    require(outcome.reason.isNotBlank()) { "notRequired evidence reason must not be blank" }
                }
            }
            is CameraConnectionEvidence.GallerySessionPrepared -> require(
                barrierEvidence.strategy == plan.galleryBootstrapStrategy,
            ) { "gallery bootstrap evidence strategy must match current plan" }
            else -> Unit
        }
        completed += barrier
        evidenceByBarrier[barrier] = barrierEvidence
        currentBarrier = CameraConnectionBarrier.entries.firstOrNull { it !in completed }
    }

    fun recordFailure(failure: CameraConnectionFailure) {
        if (firstFailure == null) firstFailure = failure
    }

    fun revisePlan(
        revisedPlan: CameraConnectionPlan,
        newFacts: CameraCompatibilityFacts,
    ) {
        check(firstFailure == null) { "failed connection state is terminal" }
        require(revisedPlan.id == plan.id) { "plan revision must retain plan id" }
        require(revisedPlan.registryVersion == plan.registryVersion) { "plan revision must retain registry version" }
        require(revisedPlan.revision > plan.revision) { "plan revision must increase" }
        val checkpoint = requireNotNull(revisedPlan.revisionCheckpoint) {
            "plan revision must record a checkpoint"
        }
        val requiredBarrier = when (checkpoint) {
            CameraPlanRevisionCheckpoint.GATT_DISCOVERY -> CameraConnectionBarrier.PAIRED_OR_RECONNECTED
            CameraPlanRevisionCheckpoint.PTP_INIT -> CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED
            CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION -> CameraConnectionBarrier.FUNCTION_NEGOTIATED
        }
        require(requiredBarrier in completed && evidenceByBarrier[requiredBarrier] != null) {
            "plan revision checkpoint requires completed typed evidence"
        }
        val mergedFacts = facts.mergeMonotonically(newFacts)
        when (checkpoint) {
            CameraPlanRevisionCheckpoint.GATT_DISCOVERY -> {
                val evidence = evidenceByBarrier[requiredBarrier] as? CameraConnectionEvidence.PairedOrReconnected
                require(evidence != null &&
                    evidence.discoveredServices.isNotEmpty() &&
                    evidence.discoveredCharacteristics.isNotEmpty()
                ) { "GATT revision requires discovered service and characteristic facts" }
                require(mergedFacts.discoveredServices.containsAll(evidence.discoveredServices) &&
                    mergedFacts.discoveredCharacteristics.containsAll(evidence.discoveredCharacteristics)
                ) { "GATT revision facts must include checkpoint UUID evidence" }
            }
            CameraPlanRevisionCheckpoint.PTP_INIT -> {
                val evidence = evidenceByBarrier[requiredBarrier] as? CameraConnectionEvidence.PtpInitAcknowledged
                require(evidence != null) { "PTP INIT revision requires typed acknowledgement evidence" }
                require(mergedFacts.successfulInit == CameraPtpInitEvidence(evidence.strategy, evidence.transport) &&
                    mergedFacts.operationTransport == evidence.transport
                ) { "PTP INIT revision facts must match acknowledgement evidence" }
            }
            CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION -> {
                val evidence = evidenceByBarrier[requiredBarrier] as? CameraConnectionEvidence.FunctionNegotiated
                require(evidence != null) { "function revision requires typed negotiation evidence" }
                val outcome = evidence.outcome
                if (outcome is CameraNegotiationOutcome.Required) {
                    require(mergedFacts.functionEvidence == outcome.evidence) {
                        "function revision facts must match negotiation evidence"
                    }
                }
            }
        }
        requireCompletedStrategiesUnchanged(revisedPlan)
        val matchedRuleId = requireNotNull(revisedPlan.matchedRuleId).takeIf { it.isNotBlank() }
            ?: error("plan revision must record a matched rule")
        val reason = requireNotNull(revisedPlan.revisionReason).takeIf { it.isNotBlank() }
            ?: error("plan revision must record a reason")
        revisions += CameraPlanRevisionRecord(
            previousRevision = plan.revision,
            newRevision = revisedPlan.revision,
            checkpoint = checkpoint,
            reason = reason,
            matchedRuleId = matchedRuleId,
            previousStrategies = plan.strategies(),
            newStrategies = revisedPlan.strategies(),
        )
        facts = mergedFacts
        plan = revisedPlan
        currentBarrier = CameraConnectionBarrier.entries.firstOrNull { it !in completed }
    }

    fun shouldReplay(barrier: CameraConnectionBarrier): Boolean = barrier !in completed

    fun snapshot(): CameraConnectionExecutionSnapshot = CameraConnectionExecutionSnapshot(
        connectionSessionID = connectionSessionID,
        generation = generation,
        planID = plan.id.value,
        planRevision = plan.revision,
        revisionHistory = revisions.toList(),
        matchedRuleID = plan.matchedRuleId,
        completedBarriers = completed.toSet(),
        evidence = evidenceByBarrier.toMap(),
        currentBarrier = currentBarrier,
        firstFailure = firstFailure,
    )

    private fun requireCompletedStrategiesUnchanged(revisedPlan: CameraConnectionPlan) {
        if (CameraConnectionBarrier.PAIRED_OR_RECONNECTED in completed) {
            require(revisedPlan.pairingStrategy == plan.pairingStrategy) {
                "completed pairing strategy must not change"
            }
        }
        if (CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY in completed) {
            require(revisedPlan.activationStrategy == plan.activationStrategy) {
                "completed activation strategy must not change"
            }
        }
        if (CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED in completed) {
            require(revisedPlan.ptpInitStrategy == plan.ptpInitStrategy) {
                "completed PTP INIT strategy must not change"
            }
        }
        if (CameraConnectionBarrier.FUNCTION_NEGOTIATED in completed) {
            require(revisedPlan.negotiationStrategy == plan.negotiationStrategy) {
                "completed negotiation strategy must not change"
            }
        }
        if (CameraConnectionBarrier.GALLERY_SESSION_PREPARED in completed) {
            require(revisedPlan.galleryBootstrapStrategy == plan.galleryBootstrapStrategy) {
                "completed gallery bootstrap strategy must not change"
            }
        }
    }

    companion object {
        fun new(
            connectionSessionID: UUID,
            generation: Long,
            facts: CameraCompatibilityFacts,
            plan: CameraConnectionPlan,
        ): CameraConnectionExecutionState {
            require(generation > 0) { "generation must be positive" }
            return CameraConnectionExecutionState(connectionSessionID, generation, facts, plan)
        }
    }
}

private fun CameraConnectionPlan.strategies() = CameraConnectionStrategies(
    pairing = pairingStrategy,
    activation = activationStrategy,
    ptpInit = ptpInitStrategy,
    negotiation = negotiationStrategy,
    galleryBootstrap = galleryBootstrapStrategy,
    initialCatalog = initialCatalogStrategy,
    retryPolicy = retryPolicy,
    requiredFacts = requiredFacts,
    bleEndpointStrategies = bleEndpointStrategies,
)

private fun allowedPtpInitStrategies(strategy: PtpInitStrategyID): Set<PtpInitStrategyID> =
    runCatching { CameraVendorPtpInitPolicy.sequenceForStrategy(strategy.value).map { PtpInitStrategyID(it.first) }.toSet() }
        .getOrElse { setOf(strategy) }

private fun CameraCompatibilityFacts.mergeMonotonically(
    newer: CameraCompatibilityFacts,
): CameraCompatibilityFacts = CameraCompatibilityFacts(
    pairingAuthorization = mergeFact(
        "pairing authorization",
        pairingAuthorization,
        newer.pairingAuthorization,
    ),
    compatibilityFamily = mergeFact("compatibility family", compatibilityFamily, newer.compatibilityFamily),
    modelName = mergeFact("model", modelName, newer.modelName),
    firmwareVersion = mergeFact("firmware", firmwareVersion, newer.firmwareVersion),
    advertisedServices = advertisedServices + newer.advertisedServices,
    discoveredServices = discoveredServices + newer.discoveredServices,
    discoveredCharacteristics = discoveredCharacteristics + newer.discoveredCharacteristics,
    successfulInit = mergeFact("successful INIT", successfulInit, newer.successfulInit),
    operationTransport = mergeFact("operation transport", operationTransport, newer.operationTransport),
    functionEvidence = mergeFact("function evidence", functionEvidence, newer.functionEvidence),
)

private fun <T> mergeFact(name: String, current: T?, newer: T?): T? {
    if (newer == null) return current
    require(current == null || current == newer) { "$name fact must not regress or conflict" }
    return newer
}
