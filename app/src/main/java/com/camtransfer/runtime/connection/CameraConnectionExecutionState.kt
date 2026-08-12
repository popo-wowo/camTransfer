package com.camtransfer.runtime.connection

import java.util.UUID

data class CameraPlanRevisionRecord(
    val previousRevision: Int,
    val newRevision: Int,
    val reason: String,
    val matchedRuleId: String?,
    val previousStrategies: CameraConnectionStrategies,
    val newStrategies: CameraConnectionStrategies,
)

class CameraConnectionExecutionState private constructor(
    val connectionSessionID: UUID,
    val generation: Long,
    val facts: CameraCompatibilityFacts,
    plan: CameraConnectionPlan,
) {
    private val completed = linkedSetOf<CameraConnectionBarrier>()
    private val evidenceByBarrier = linkedMapOf<CameraConnectionBarrier, CameraConnectionEvidence>()
    private val revisions = mutableListOf<CameraPlanRevisionRecord>()

    var plan: CameraConnectionPlan = plan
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

    fun complete(barrier: CameraConnectionBarrier, barrierEvidence: CameraConnectionEvidence) {
        require(barrier !in completed) { "completed barriers must not be replayed" }
        require(barrierEvidence.planRevision == plan.revision) { "evidence plan revision must match current plan" }
        require(barrierEvidence.ruleId.isNotBlank()) { "evidence rule id must not be blank" }
        when (barrierEvidence) {
            is CameraConnectionEvidence.NotRequired -> require(barrierEvidence.reason.isNotBlank()) {
                "notRequired evidence reason must not be blank"
            }
            is CameraConnectionEvidence.Observed -> require(barrierEvidence.description.isNotBlank()) {
                "observed evidence description must not be blank"
            }
        }
        completed += barrier
        evidenceByBarrier[barrier] = barrierEvidence
        currentBarrier = CameraConnectionBarrier.entries.firstOrNull { it !in completed }
    }

    fun recordFailure(failure: CameraConnectionFailure) {
        if (firstFailure == null) firstFailure = failure
    }

    fun revisePlan(revisedPlan: CameraConnectionPlan) {
        require(revisedPlan.id == plan.id) { "plan revision must retain plan id" }
        require(revisedPlan.revision > plan.revision) { "plan revision must increase" }
        val reason = requireNotNull(revisedPlan.revisionReason).takeIf { it.isNotBlank() }
            ?: error("plan revision must record a reason")
        revisions += CameraPlanRevisionRecord(
            previousRevision = plan.revision,
            newRevision = revisedPlan.revision,
            reason = reason,
            matchedRuleId = revisedPlan.matchedRuleId,
            previousStrategies = plan.strategies(),
            newStrategies = revisedPlan.strategies(),
        )
        plan = revisedPlan
        currentBarrier = CameraConnectionBarrier.entries.firstOrNull { it !in completed }
    }

    fun shouldReplay(barrier: CameraConnectionBarrier): Boolean = barrier !in completed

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
)
