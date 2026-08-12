package com.camtransfer.runtime.connection

enum class CameraUnresolvedFact {
    COMPATIBILITY_FAMILY,
    MODEL,
    FIRMWARE,
    REQUIRED_GATT_CAPABILITIES,
    TYPED_WIRE_EVIDENCE,
}

enum class CameraDecisionConfidence {
    NONE,
    LOW,
    MEDIUM,
    HIGH,
}

data class CameraRejectedRule(
    val ruleId: String,
    val reasons: Set<CameraRuleRejectionReason>,
)

data class CameraConnectionPlanDecision(
    val plan: CameraConnectionPlan,
    val matchedRuleIds: List<String>,
    val rejectedRules: List<CameraRejectedRule>,
    val unresolvedFacts: Set<CameraUnresolvedFact>,
    val confidence: CameraDecisionConfidence,
)

object CameraConnectionPlanResolver {
    fun resolve(
        facts: CameraCompatibilityFacts,
        registry: CameraCompatibilityRegistry,
    ): CameraConnectionPlanDecision {
        val evaluated = registry.rules.map { rule -> rule to rule.rejectionReasons(facts) }
        val selected = evaluated
            .filter { (_, reasons) -> reasons.isEmpty() }
            .maxByOrNull { (rule, _) -> rule.evidenceTier.priority }
            ?.first
        val rejected = evaluated.mapNotNull { (rule, reasons) ->
            when {
                rule == selected -> null
                reasons.isNotEmpty() -> CameraRejectedRule(rule.id, reasons)
                else -> CameraRejectedRule(rule.id, setOf(CameraRuleRejectionReason.LOWER_PRIORITY))
            }
        }
        if (selected == null) {
            return CameraConnectionPlanDecision(
                plan = CameraConnectionPlan.unsupported(registry.version),
                matchedRuleIds = emptyList(),
                rejectedRules = rejected,
                unresolvedFacts = unresolvedFacts(facts, registry),
                confidence = CameraDecisionConfidence.NONE,
            )
        }
        val strategies = selected.strategies
        return CameraConnectionPlanDecision(
            plan = CameraConnectionPlan(
                id = CameraConnectionPlanID("registry-${registry.version}:${selected.id}"),
                revision = 1,
                registryVersion = registry.version,
                supportStatus = selected.supportStatus,
                pairingStrategy = strategies.pairing,
                activationStrategy = strategies.activation,
                ptpInitStrategy = strategies.ptpInit,
                negotiationStrategy = strategies.negotiation,
                galleryBootstrapStrategy = strategies.galleryBootstrap,
                initialCatalogStrategy = strategies.initialCatalog,
                retryPolicy = strategies.retryPolicy,
                matchedRuleId = selected.id,
            ),
            matchedRuleIds = listOf(selected.id),
            rejectedRules = rejected,
            unresolvedFacts = unresolvedFacts(facts, registry),
            confidence = when (selected.evidenceTier) {
                CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
                CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                -> CameraDecisionConfidence.HIGH
                CameraCompatibilityEvidenceTier.VERIFIED_FIRMWARE,
                CameraCompatibilityEvidenceTier.VERIFIED_MODEL,
                -> CameraDecisionConfidence.MEDIUM
                CameraCompatibilityEvidenceTier.FAMILY_BASELINE -> CameraDecisionConfidence.LOW
            },
        )
    }

    private fun unresolvedFacts(
        facts: CameraCompatibilityFacts,
        registry: CameraCompatibilityRegistry,
    ): Set<CameraUnresolvedFact> = buildSet {
        if (facts.compatibilityFamily == null) add(CameraUnresolvedFact.COMPATIBILITY_FAMILY)
        if (facts.modelName == null) add(CameraUnresolvedFact.MODEL)
        if (facts.firmwareVersion == null) add(CameraUnresolvedFact.FIRMWARE)
        val capabilityRules = registry.rules.filter {
            it.requiredAdvertisedServices.isNotEmpty() || it.requiredDiscoveredCharacteristics.isNotEmpty()
        }
        if (capabilityRules.isNotEmpty() && capabilityRules.none { rule ->
                facts.advertisedServices.containsAll(rule.requiredAdvertisedServices) &&
                    facts.discoveredCharacteristics.containsAll(rule.requiredDiscoveredCharacteristics)
            }
        ) {
            add(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES)
        }
        if (facts.successfulInit == null && facts.operationTransport == null && facts.functionEvidence == null) {
            add(CameraUnresolvedFact.TYPED_WIRE_EVIDENCE)
        }
    }
}
