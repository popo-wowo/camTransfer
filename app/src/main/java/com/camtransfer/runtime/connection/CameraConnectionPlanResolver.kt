package com.camtransfer.runtime.connection

enum class CameraUnresolvedFact {
    PAIRING_WRITE_AUTHORIZATION,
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

enum class CameraDecisionReason {
    AMBIGUOUS_HIGHEST_PRIORITY,
    EQUIVALENT_RULES_STABLE_SELECTION,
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
    val decisionReasons: Set<CameraDecisionReason> = emptySet(),
)

object CameraConnectionPlanResolver {
    fun resolve(
        facts: CameraCompatibilityFacts,
        registry: CameraCompatibilityRegistry,
    ): CameraConnectionPlanDecision {
        val evaluated = registry.rules.map { rule -> rule to rule.rejectionReasons(facts) }
        val matching = evaluated.filter { (_, reasons) -> reasons.isEmpty() }.map { it.first }
        val highestPriority = matching.maxOfOrNull { it.evidenceTier.priority }
        val highestRules = matching
            .filter { it.evidenceTier.priority == highestPriority }
            .sortedBy { it.id }
        val equivalentHighestRules = highestRules
            .map { it.supportStatus to it.strategies }
            .distinct()
            .size <= 1
        val ambiguous = highestRules.size > 1 && !equivalentHighestRules
        val selected = highestRules.firstOrNull().takeUnless { ambiguous }
        val rejected = evaluated.mapNotNull { (rule, reasons) ->
            when {
                rule == selected -> null
                reasons.isNotEmpty() -> CameraRejectedRule(rule.id, reasons)
                ambiguous && rule in highestRules -> CameraRejectedRule(
                    rule.id,
                    setOf(CameraRuleRejectionReason.AMBIGUOUS_HIGHEST_PRIORITY),
                )
                rule in highestRules -> CameraRejectedRule(
                    rule.id,
                    setOf(CameraRuleRejectionReason.EQUIVALENT_RULE_STABLE_SELECTION),
                )
                else -> CameraRejectedRule(rule.id, setOf(CameraRuleRejectionReason.LOWER_PRIORITY))
            }
        }
        if (selected == null) {
            return CameraConnectionPlanDecision(
                plan = CameraConnectionPlan.unsupported(registry.version),
                matchedRuleIds = highestRules.map { it.id },
                rejectedRules = rejected,
                unresolvedFacts = unresolvedFacts(facts, registry),
                confidence = CameraDecisionConfidence.NONE,
                decisionReasons = if (ambiguous) {
                    setOf(CameraDecisionReason.AMBIGUOUS_HIGHEST_PRIORITY)
                } else {
                    emptySet()
                },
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
                requiredFacts = strategies.requiredFacts,
                matchedRuleId = selected.id,
                bleEndpointStrategies = strategies.bleEndpointStrategies,
            ),
            matchedRuleIds = highestRules.map { it.id },
            rejectedRules = rejected,
            unresolvedFacts = unresolvedFacts(facts, registry),
            confidence = when (selected.evidenceTier) {
                CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
                CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                -> CameraDecisionConfidence.HIGH
                CameraCompatibilityEvidenceTier.VERIFIED_FIRMWARE,
                CameraCompatibilityEvidenceTier.VERIFIED_MODEL,
                -> CameraDecisionConfidence.MEDIUM
                CameraCompatibilityEvidenceTier.BOOTSTRAP,
                CameraCompatibilityEvidenceTier.FAMILY_BASELINE -> CameraDecisionConfidence.LOW
            },
            decisionReasons = if (highestRules.size > 1) {
                setOf(CameraDecisionReason.EQUIVALENT_RULES_STABLE_SELECTION)
            } else {
                emptySet()
            },
        )
    }

    private fun unresolvedFacts(
        facts: CameraCompatibilityFacts,
        registry: CameraCompatibilityRegistry,
    ): Set<CameraUnresolvedFact> = buildSet {
        if (facts.pairingAuthorization == null && registry.rules.any {
                CameraRequiredCompatibilityFact.PAIRING_WRITE_AUTHORIZATION in it.strategies.requiredFacts
            }
        ) {
            add(CameraUnresolvedFact.PAIRING_WRITE_AUTHORIZATION)
        }
        if (facts.compatibilityFamily == null) add(CameraUnresolvedFact.COMPATIBILITY_FAMILY)
        if (facts.modelName == null) add(CameraUnresolvedFact.MODEL)
        if (facts.firmwareVersion == null) add(CameraUnresolvedFact.FIRMWARE)
        val capabilityRules = registry.rules.filter { rule ->
            (facts.compatibilityFamily == null || rule.family == null || rule.family == facts.compatibilityFamily) &&
                (facts.modelName == null || rule.model == null || rule.model == facts.modelName) &&
                (facts.firmwareVersion == null || rule.firmwareVersion == null ||
                    rule.firmwareVersion == facts.firmwareVersion) &&
                (rule.requiredAdvertisedServices.isNotEmpty() || rule.requiredDiscoveredServices.isNotEmpty() ||
                    rule.requiredDiscoveredCharacteristics.isNotEmpty())
        }
        if (capabilityRules.isNotEmpty() && capabilityRules.none { rule ->
                facts.advertisedServices.containsAll(rule.requiredAdvertisedServices) &&
                    facts.discoveredServices.containsAll(rule.requiredDiscoveredServices) &&
                    facts.discoveredCharacteristics.containsAll(rule.requiredDiscoveredCharacteristics)
            }
        ) {
            add(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES)
        }
        if (facts.successfulInit == null && facts.operationTransport == null && facts.functionEvidence == null) {
            add(CameraUnresolvedFact.TYPED_WIRE_EVIDENCE)
        }
    }

    internal fun unresolvedRequiredFacts(
        facts: CameraCompatibilityFacts,
        requiredFacts: Set<CameraRequiredCompatibilityFact>,
    ): Set<CameraUnresolvedFact> = buildSet {
        if (CameraRequiredCompatibilityFact.PAIRING_WRITE_AUTHORIZATION in requiredFacts &&
            facts.pairingAuthorization == null
        ) {
            add(CameraUnresolvedFact.PAIRING_WRITE_AUTHORIZATION)
        }
        if (CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY in requiredFacts &&
            facts.compatibilityFamily == null
        ) {
            add(CameraUnresolvedFact.COMPATIBILITY_FAMILY)
        }
        if (CameraRequiredCompatibilityFact.GATT_CAPABILITIES in requiredFacts &&
            (facts.discoveredServices.isEmpty() || facts.discoveredCharacteristics.isEmpty())
        ) {
            add(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES)
        }
        if (CameraRequiredCompatibilityFact.PTP_INIT in requiredFacts &&
            (facts.successfulInit == null || facts.operationTransport == null)
        ) {
            add(CameraUnresolvedFact.TYPED_WIRE_EVIDENCE)
        }
    }
}
