package com.camtransfer.runtime.connection

import java.util.UUID

enum class CameraSupportStatus {
    VERIFIED,
    EXPERIMENTAL,
    UNSUPPORTED,
}

enum class CameraCompatibilityEvidenceTier(val priority: Int) {
    BOOTSTRAP(0),
    FAMILY_BASELINE(1),
    VERIFIED_MODEL(2),
    VERIFIED_FIRMWARE(3),
    GATT_CAPABILITIES(4),
    TYPED_WIRE_EVIDENCE(5),
}

data class CameraRuleProvenance(
    val source: String,
    val evidence: String,
) {
    init {
        require(source.isNotBlank()) { "provenance source must not be blank" }
        require(evidence.isNotBlank()) { "provenance evidence must not be blank" }
    }
}

enum class CameraRuleRejectionReason {
    BOOTSTRAP_PHASE,
    FAMILY,
    MODEL,
    FIRMWARE,
    REQUIRED_SERVICES,
    REQUIRED_DISCOVERED_SERVICES,
    REQUIRED_CHARACTERISTICS,
    SUCCESSFUL_INIT,
    OPERATION_TRANSPORT,
    FUNCTION_EVIDENCE,
    REQUIRED_PAIRING_WRITE_AUTHORIZATION_FACT,
    REQUIRED_COMPATIBILITY_FAMILY_FACT,
    REQUIRED_GATT_CAPABILITY_FACTS,
    REQUIRED_PTP_INIT_FACTS,
    LOWER_PRIORITY,
    AMBIGUOUS_HIGHEST_PRIORITY,
    EQUIVALENT_RULE_STABLE_SELECTION,
}

class CameraCompatibilityRule(
    val id: String,
    val evidenceTier: CameraCompatibilityEvidenceTier,
    val bootstrapOnly: Boolean = false,
    val family: CameraCompatibilityFamily? = null,
    val model: String? = null,
    val firmwareVersion: String? = null,
    requiredAdvertisedServices: Set<UUID> = emptySet(),
    requiredDiscoveredServices: Set<UUID> = emptySet(),
    requiredDiscoveredCharacteristics: Set<UUID> = emptySet(),
    val successfulInit: CameraPtpInitEvidence? = null,
    val operationTransport: CameraPtpTransport? = null,
    val functionEvidence: CameraFunctionEvidence? = null,
    val supportStatus: CameraSupportStatus,
    val provenance: CameraRuleProvenance,
    val strategies: CameraConnectionStrategies,
) {
    val requiredAdvertisedServices: Set<UUID> = requiredAdvertisedServices.toSet()
    val requiredDiscoveredServices: Set<UUID> = requiredDiscoveredServices.toSet()
    val requiredDiscoveredCharacteristics: Set<UUID> = requiredDiscoveredCharacteristics.toSet()

    init {
        require(id.isNotBlank()) { "rule id must not be blank" }
        if (supportStatus != CameraSupportStatus.UNSUPPORTED) {
            require(strategies.isExecutable) { "supported rules require executable strategies" }
        } else {
            require(strategies == CameraConnectionStrategies.unsupported()) {
                "unsupported rules must use only unsupported strategies and retry policy"
            }
        }
        if (CameraRequiredCompatibilityFact.PTP_INIT in strategies.requiredFacts) {
            require(successfulInit != null && operationTransport != null) {
                "PTP-required strategies must declare INIT and operation transport predicates"
            }
        }
        when (evidenceTier) {
            CameraCompatibilityEvidenceTier.BOOTSTRAP -> Unit
            CameraCompatibilityEvidenceTier.FAMILY_BASELINE -> requireNotNull(family)
            CameraCompatibilityEvidenceTier.VERIFIED_MODEL -> require(!model.isNullOrBlank())
            CameraCompatibilityEvidenceTier.VERIFIED_FIRMWARE -> require(!firmwareVersion.isNullOrBlank())
            CameraCompatibilityEvidenceTier.GATT_CAPABILITIES -> require(
                requiredAdvertisedServices.isNotEmpty() || requiredDiscoveredServices.isNotEmpty() ||
                    requiredDiscoveredCharacteristics.isNotEmpty(),
            )
            CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE -> require(
                successfulInit != null || operationTransport != null || functionEvidence != null,
            )
        }
    }

    fun matches(facts: CameraCompatibilityFacts): Boolean = rejectionReasons(facts).isEmpty()

    fun rejectionReasons(facts: CameraCompatibilityFacts): Set<CameraRuleRejectionReason> = buildSet {
        if (bootstrapOnly && !facts.bootstrap) add(CameraRuleRejectionReason.BOOTSTRAP_PHASE)
        if (family != null && family != facts.compatibilityFamily) add(CameraRuleRejectionReason.FAMILY)
        if (model != null && model != facts.modelName) add(CameraRuleRejectionReason.MODEL)
        if (firmwareVersion != null && firmwareVersion != facts.firmwareVersion) {
            add(CameraRuleRejectionReason.FIRMWARE)
        }
        if (!facts.advertisedServices.containsAll(requiredAdvertisedServices)) {
            add(CameraRuleRejectionReason.REQUIRED_SERVICES)
        }
        if (!facts.discoveredServices.containsAll(requiredDiscoveredServices)) {
            add(CameraRuleRejectionReason.REQUIRED_DISCOVERED_SERVICES)
        }
        if (!facts.discoveredCharacteristics.containsAll(requiredDiscoveredCharacteristics)) {
            add(CameraRuleRejectionReason.REQUIRED_CHARACTERISTICS)
        }
        if (successfulInit != null && successfulInit != facts.successfulInit) {
            add(CameraRuleRejectionReason.SUCCESSFUL_INIT)
        }
        if (operationTransport != null && operationTransport != facts.operationTransport) {
            add(CameraRuleRejectionReason.OPERATION_TRANSPORT)
        }
        if (functionEvidence != null && functionEvidence != facts.functionEvidence) {
            add(CameraRuleRejectionReason.FUNCTION_EVIDENCE)
        }
        CameraConnectionPlanResolver.unresolvedRequiredFacts(facts, strategies.requiredFacts).forEach { unresolved ->
            add(
                when (unresolved) {
                    CameraUnresolvedFact.PAIRING_WRITE_AUTHORIZATION ->
                        CameraRuleRejectionReason.REQUIRED_PAIRING_WRITE_AUTHORIZATION_FACT
                    CameraUnresolvedFact.COMPATIBILITY_FAMILY ->
                        CameraRuleRejectionReason.REQUIRED_COMPATIBILITY_FAMILY_FACT
                    CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES ->
                        CameraRuleRejectionReason.REQUIRED_GATT_CAPABILITY_FACTS
                    CameraUnresolvedFact.TYPED_WIRE_EVIDENCE ->
                        CameraRuleRejectionReason.REQUIRED_PTP_INIT_FACTS
                    CameraUnresolvedFact.MODEL,
                    CameraUnresolvedFact.FIRMWARE,
                    -> error("model and firmware are not executable required facts")
                },
            )
        }
    }
}

class CameraCompatibilityRegistry(
    val schemaVersion: Int,
    val version: Int,
    rules: List<CameraCompatibilityRule>,
) {
    private val ruleSnapshot = rules.toList()

    val rules: List<CameraCompatibilityRule>
        get() = ruleSnapshot.toList()

    init {
        require(schemaVersion > 0) { "schemaVersion must be positive" }
        require(version > 0) { "version must be positive" }
        require(ruleSnapshot.map { it.id }.distinct().size == ruleSnapshot.size) { "rule ids must be unique" }
    }
}
