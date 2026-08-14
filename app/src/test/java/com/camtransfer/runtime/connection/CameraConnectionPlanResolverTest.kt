package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraConnectionPlanResolverTest {
    private val service = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val characteristic = UUID.fromString("00000000-0000-0000-0000-000000000002")

    @Test
    fun typedWireEvidenceWinsOverGattModelAndFamily() {
        val registry = CameraCompatibilityRegistry(
            schemaVersion = 1,
            version = 3,
            rules = listOf(
                rule("family", CameraCompatibilityEvidenceTier.FAMILY_BASELINE, family = CameraCompatibilityFamily.RED, strategy = "family"),
                rule("model", CameraCompatibilityEvidenceTier.VERIFIED_MODEL, family = CameraCompatibilityFamily.RED, model = "X-T5", strategy = "model"),
                rule("gatt", CameraCompatibilityEvidenceTier.GATT_CAPABILITIES, family = CameraCompatibilityFamily.RED, requiredChars = setOf(characteristic), strategy = "gatt"),
                rule("wire", CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE, family = CameraCompatibilityFamily.RED, requiredChars = setOf(characteristic), init = CameraPtpInitEvidence(PtpInitStrategyID("wire-init"), CameraPtpTransport.CAMERA_VENDOR_LEGACY), strategy = "wire"),
            ),
        )
        val facts = CameraCompatibilityFacts(
            compatibilityFamily = CameraCompatibilityFamily.RED,
            modelName = "X-T5",
            advertisedServices = setOf(service),
            discoveredServices = setOf(service),
            discoveredCharacteristics = setOf(characteristic),
            successfulInit = CameraPtpInitEvidence(PtpInitStrategyID("wire-init"), CameraPtpTransport.CAMERA_VENDOR_LEGACY),
        )

        val decision = CameraConnectionPlanResolver.resolve(facts, registry)

        assertEquals(CameraSupportStatus.VERIFIED, decision.plan.supportStatus)
        assertEquals("wire", decision.matchedRuleIds.single())
        assertTrue(decision.rejectedRules.any { it.ruleId == "gatt" })
        assertEquals(CameraDecisionConfidence.HIGH, decision.confidence)
    }

    @Test
    fun gattCapabilitiesWinOverVerifiedFirmwareAndModel() {
        val registry = CameraCompatibilityRegistry(
            schemaVersion = 1,
            version = 3,
            rules = listOf(
                rule("model", CameraCompatibilityEvidenceTier.VERIFIED_MODEL, family = CameraCompatibilityFamily.RED, model = "X-T5", strategy = "model"),
                rule("firmware", CameraCompatibilityEvidenceTier.VERIFIED_FIRMWARE, family = CameraCompatibilityFamily.RED, firmware = "4.20", strategy = "firmware"),
                rule("gatt", CameraCompatibilityEvidenceTier.GATT_CAPABILITIES, family = CameraCompatibilityFamily.RED, requiredChars = setOf(characteristic), strategy = "gatt"),
            ),
        )
        val facts = CameraCompatibilityFacts(
            compatibilityFamily = CameraCompatibilityFamily.RED,
            modelName = "X-T5",
            firmwareVersion = "4.20",
            advertisedServices = setOf(service),
            discoveredServices = setOf(service),
            discoveredCharacteristics = setOf(characteristic),
        )

        val decision = CameraConnectionPlanResolver.resolve(facts, registry)

        assertEquals("gatt", decision.matchedRuleIds.single())
        assertEquals(PtpInitStrategyID("gatt"), decision.plan.ptpInitStrategy)
    }

    @Test
    fun unknownFactsNeverDefaultToLegacyAndMissingCapabilitiesAreUnresolved() {
        val registry = CameraCompatibilityRegistry(
            schemaVersion = 1,
            version = 1,
            rules = listOf(
                rule("red-gatt", CameraCompatibilityEvidenceTier.GATT_CAPABILITIES, family = CameraCompatibilityFamily.RED, requiredChars = setOf(characteristic), strategy = "red"),
                rule("legacy-family", CameraCompatibilityEvidenceTier.FAMILY_BASELINE, family = CameraCompatibilityFamily.LEGACY, strategy = "legacy"),
            ),
        )

        val decision = CameraConnectionPlanResolver.resolve(CameraCompatibilityFacts(), registry)

        assertEquals(CameraSupportStatus.UNSUPPORTED, decision.plan.supportStatus)
        assertEquals(PtpInitStrategyID.UNSUPPORTED, decision.plan.ptpInitStrategy)
        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.COMPATIBILITY_FAMILY))
        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES))
    }

    @Test
    fun unrelatedFamilyCapabilityRuleCannotClearGattUnresolved() {
        val legacyCharacteristic = UUID.fromString("00000000-0000-0000-0000-000000000003")
        val registry = CameraCompatibilityRegistry(
            schemaVersion = 1,
            version = 10,
            rules = listOf(
                rule(
                    "red-gatt",
                    CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                    family = CameraCompatibilityFamily.RED,
                    requiredChars = setOf(characteristic),
                    strategy = "red",
                ),
                rule(
                    "legacy-gatt",
                    CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                    family = CameraCompatibilityFamily.LEGACY,
                    requiredChars = setOf(legacyCharacteristic),
                    strategy = "legacy",
                ),
            ),
        )
        val facts = CameraCompatibilityFacts(
            compatibilityFamily = CameraCompatibilityFamily.RED,
            advertisedServices = setOf(service),
            discoveredServices = setOf(service),
            discoveredCharacteristics = setOf(legacyCharacteristic),
        )

        val decision = CameraConnectionPlanResolver.resolve(facts, registry)

        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES))
    }

    @Test
    fun requiredFamilyGattAndPtpFactsFailClosedInsteadOfUsingGenericStrategy() {
        val requiredFacts = setOf(
            CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY,
            CameraRequiredCompatibilityFact.GATT_CAPABILITIES,
            CameraRequiredCompatibilityFact.PTP_INIT,
        )
        val generic = CameraCompatibilityRule(
            id = "generic",
            evidenceTier = CameraCompatibilityEvidenceTier.BOOTSTRAP,
            bootstrapOnly = true,
            requiredDiscoveredServices = setOf(service),
            requiredDiscoveredCharacteristics = setOf(characteristic),
            successfulInit = CameraPtpInitEvidence(
                PtpInitStrategyID.VERIFIED_LEGACY_CLIENT_IP,
                CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            ),
            operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            supportStatus = CameraSupportStatus.EXPERIMENTAL,
            provenance = CameraRuleProvenance("test", "generic-required-facts"),
            strategies = CameraConnectionStrategies.baseline(requiredFacts),
        )

        val decision = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(bootstrap = true, modelName = "X-T5"),
            CameraCompatibilityRegistry(1, 12, listOf(generic)),
        )

        assertEquals(CameraSupportStatus.UNSUPPORTED, decision.plan.supportStatus)
        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.COMPATIBILITY_FAMILY))
        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.REQUIRED_GATT_CAPABILITIES))
        assertTrue(decision.unresolvedFacts.contains(CameraUnresolvedFact.TYPED_WIRE_EVIDENCE))
    }

    @Test
    fun resolvedRequiredFactsAreCopiedToExecutablePlan() {
        val requiredFacts = setOf(
            CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY,
            CameraRequiredCompatibilityFact.GATT_CAPABILITIES,
            CameraRequiredCompatibilityFact.PTP_INIT,
        )
        val init = CameraPtpInitEvidence(
            PtpInitStrategyID.VERIFIED_LEGACY_CLIENT_IP,
            CameraPtpTransport.CAMERA_VENDOR_LEGACY,
        )
        val rule = CameraCompatibilityRule(
            id = "generic-wire",
            evidenceTier = CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
            requiredDiscoveredServices = setOf(service),
            requiredDiscoveredCharacteristics = setOf(characteristic),
            successfulInit = init,
            operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            supportStatus = CameraSupportStatus.EXPERIMENTAL,
            provenance = CameraRuleProvenance("test", "resolved-required-facts"),
            strategies = CameraConnectionStrategies.baseline(requiredFacts),
        )

        val decision = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                compatibilityFamily = CameraCompatibilityFamily.RED,
                modelName = "unknown-future-model",
                discoveredServices = setOf(service),
                discoveredCharacteristics = setOf(characteristic),
                successfulInit = init,
                operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            ),
            CameraCompatibilityRegistry(1, 13, listOf(rule)),
        )

        assertEquals(CameraSupportStatus.EXPERIMENTAL, decision.plan.supportStatus)
        assertEquals(requiredFacts, decision.plan.requiredFacts)
    }

    @Test
    fun resolverCannotProduceSupportedPlanWithUnsupportedStrategyOrRetry() {
        val invalidStrategies = CameraConnectionStrategies.baseline(emptySet()).copy(
            ptpInit = PtpInitStrategyID.UNSUPPORTED,
        )

        assertThrows(IllegalArgumentException::class.java) {
            CameraCompatibilityRule(
                id = "invalid",
                evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                family = CameraCompatibilityFamily.RED,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance("test", "invalid"),
                strategies = invalidStrategies,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraCompatibilityRule(
                id = "invalid-retry",
                evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                family = CameraCompatibilityFamily.RED,
                supportStatus = CameraSupportStatus.VERIFIED,
                provenance = CameraRuleProvenance("test", "invalid-retry"),
                strategies = CameraConnectionStrategies.baseline(emptySet()).copy(
                    retryPolicy = CameraConnectionRetryPolicy.UNSUPPORTED,
                ),
            )
        }
    }

    @Test
    fun conflictingHighestPriorityRulesResolveSafeUnsupportedWithAmbiguityMetadata() {
        val verified = rule(
            "gatt-verified",
            CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            family = CameraCompatibilityFamily.RED,
            requiredChars = setOf(characteristic),
            strategy = "verified",
        )
        val experimental = rule(
            "gatt-experimental",
            CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            family = CameraCompatibilityFamily.RED,
            requiredChars = setOf(characteristic),
            strategy = "experimental",
            supportStatus = CameraSupportStatus.EXPERIMENTAL,
        )
        val decision = CameraConnectionPlanResolver.resolve(
            fullGattFacts(),
            CameraCompatibilityRegistry(1, 8, listOf(verified, experimental)),
        )

        assertEquals(CameraSupportStatus.UNSUPPORTED, decision.plan.supportStatus)
        assertEquals(listOf("gatt-experimental", "gatt-verified"), decision.matchedRuleIds)
        assertTrue(decision.decisionReasons.contains(CameraDecisionReason.AMBIGUOUS_HIGHEST_PRIORITY))
        assertTrue(decision.rejectedRules.all {
            it.reasons.contains(CameraRuleRejectionReason.AMBIGUOUS_HIGHEST_PRIORITY)
        })
        assertEquals(CameraDecisionConfidence.NONE, decision.confidence)
    }

    @Test
    fun equivalentHighestPriorityRulesUseStableLexicographicRuleId() {
        val ruleB = rule(
            "gatt-b",
            CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            family = CameraCompatibilityFamily.RED,
            requiredChars = setOf(characteristic),
            strategy = "same",
        )
        val ruleA = rule(
            "gatt-a",
            CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            family = CameraCompatibilityFamily.RED,
            requiredChars = setOf(characteristic),
            strategy = "same",
        )
        val first = CameraConnectionPlanResolver.resolve(
            fullGattFacts(),
            CameraCompatibilityRegistry(1, 9, listOf(ruleB, ruleA)),
        )
        val reversed = CameraConnectionPlanResolver.resolve(
            fullGattFacts(),
            CameraCompatibilityRegistry(1, 9, listOf(ruleA, ruleB)),
        )

        assertEquals("gatt-a", first.plan.matchedRuleId)
        assertEquals(first.plan, reversed.plan)
        assertEquals(listOf("gatt-a", "gatt-b"), first.matchedRuleIds)
        assertTrue(first.decisionReasons.contains(CameraDecisionReason.EQUIVALENT_RULES_STABLE_SELECTION))
        assertFalse(first.decisionReasons.contains(CameraDecisionReason.AMBIGUOUS_HIGHEST_PRIORITY))
    }

    private fun fullGattFacts() = CameraCompatibilityFacts(
        compatibilityFamily = CameraCompatibilityFamily.RED,
        advertisedServices = setOf(service),
        discoveredServices = setOf(service),
        discoveredCharacteristics = setOf(characteristic),
    )

    private fun rule(
        id: String,
        tier: CameraCompatibilityEvidenceTier,
        family: CameraCompatibilityFamily,
        model: String? = null,
        firmware: String? = null,
        requiredChars: Set<UUID> = emptySet(),
        init: CameraPtpInitEvidence? = null,
        strategy: String,
        supportStatus: CameraSupportStatus = CameraSupportStatus.VERIFIED,
    ) = CameraCompatibilityRule(
        id = id,
        evidenceTier = tier,
        family = family,
        model = model,
        firmwareVersion = firmware,
        requiredAdvertisedServices = setOf(service),
        requiredDiscoveredServices = setOf(service),
        requiredDiscoveredCharacteristics = requiredChars,
        successfulInit = init,
        supportStatus = supportStatus,
        provenance = CameraRuleProvenance("test", id),
        strategies = CameraConnectionStrategies(
            pairing = PairingStrategyID(strategy),
            activation = ActivationStrategyID(strategy),
            ptpInit = PtpInitStrategyID(strategy),
            negotiation = SessionNegotiationStrategyID(strategy),
            galleryBootstrap = GalleryBootstrapStrategyID(strategy),
            initialCatalog = InitialCatalogStrategyID(strategy),
            retryPolicy = CameraConnectionRetryPolicy.DEFAULT,
            requiredFacts = emptySet(),
        ),
    )
}
