package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCompatibilityRegistryTest {
    @Test
    fun bootstrapRuleMatchesOnlyBeforeGattFactsAndUnknownPostGattFailsClosed() {
        val bootstrap = CameraCompatibilityRule(
            id = "bootstrap",
            evidenceTier = CameraCompatibilityEvidenceTier.BOOTSTRAP,
            bootstrapOnly = true,
            supportStatus = CameraSupportStatus.EXPERIMENTAL,
            provenance = CameraRuleProvenance("test", "pre-gatt-only"),
            strategies = CameraConnectionStrategies.baseline(emptySet()),
        )
        val registry = CameraCompatibilityRegistry(1, 1, listOf(bootstrap))

        assertEquals(
            CameraSupportStatus.EXPERIMENTAL,
            CameraConnectionPlanResolver.resolve(CameraCompatibilityFacts(bootstrap = true), registry).plan.supportStatus,
        )
        assertEquals(
            CameraSupportStatus.UNSUPPORTED,
            CameraConnectionPlanResolver.resolve(CameraCompatibilityFacts(bootstrap = false), registry).plan.supportStatus,
        )
    }

    @Test
    fun registryIsVersionedReadOnlyAndKeepsRuleProvenance() {
        val rule = CameraCompatibilityRule(
            id = "family-red-baseline",
            evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
            family = CameraCompatibilityFamily.RED,
            requiredAdvertisedServices = setOf(UUID.fromString("00000000-0000-0000-0000-000000000001")),
            requiredDiscoveredCharacteristics = emptySet(),
            supportStatus = CameraSupportStatus.VERIFIED,
            provenance = CameraRuleProvenance(source = "same-device-capture", evidence = "capture-001"),
            strategies = CameraConnectionStrategies.baseline(emptySet()),
        )
        val registry = CameraCompatibilityRegistry(schemaVersion = 1, version = 7, rules = listOf(rule))

        assertEquals(1, registry.schemaVersion)
        assertEquals(7, registry.version)
        assertEquals("same-device-capture", registry.rules.single().provenance.source)
        assertEquals("capture-001", registry.rules.single().provenance.evidence)
        assertFalse(registry.rules === registry.rules)
    }

    @Test
    fun ruleRejectsMissingRequiredGattCapabilitiesInsteadOfMatchingByModel() {
        val service = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val characteristic = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val rule = CameraCompatibilityRule(
            id = "red-gatt",
            evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            family = CameraCompatibilityFamily.RED,
            model = "X-T5",
            requiredAdvertisedServices = setOf(service),
            requiredDiscoveredCharacteristics = setOf(characteristic),
            supportStatus = CameraSupportStatus.VERIFIED,
            provenance = CameraRuleProvenance("gatt-capture", "capture-002"),
            strategies = CameraConnectionStrategies.baseline(emptySet()),
        )
        val missing = CameraCompatibilityFacts(
            compatibilityFamily = CameraCompatibilityFamily.RED,
            modelName = "X-T5",
            advertisedServices = setOf(service),
            discoveredCharacteristics = emptySet(),
        )

        assertFalse(rule.matches(missing))
        assertTrue(rule.rejectionReasons(missing).contains(CameraRuleRejectionReason.REQUIRED_CHARACTERISTICS))
    }

    @Test
    fun factsKeepTransportAsAnIndependentTypedFactAndRuleSnapshotsAreImmutable() {
        val service = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val mutableServices = mutableSetOf(service)
        val rule = CameraCompatibilityRule(
            id = "transport",
            evidenceTier = CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
            operationTransport = CameraPtpTransport.STANDARD_PTP_IP,
            supportStatus = CameraSupportStatus.VERIFIED,
            provenance = CameraRuleProvenance("typed-capture", "capture-003"),
            strategies = CameraConnectionStrategies.baseline(emptySet()),
            requiredAdvertisedServices = mutableServices,
        )
        mutableServices.clear()
        val facts = CameraCompatibilityFacts(operationTransport = CameraPtpTransport.STANDARD_PTP_IP)

        assertEquals(CameraPtpTransport.STANDARD_PTP_IP, facts.operationTransport)
        assertEquals(setOf(service), rule.requiredAdvertisedServices)
    }

    @Test
    fun discoveredServicesAreIndependentSnapshotsWithDistinctRejectionReason() {
        val advertised = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val discovered = UUID.fromString("00000000-0000-0000-0000-000000000004")
        val mutableDiscovered = mutableSetOf(discovered)
        val facts = CameraCompatibilityFacts(
            advertisedServices = setOf(advertised),
            discoveredServices = mutableDiscovered,
        )
        mutableDiscovered.clear()
        val rule = CameraCompatibilityRule(
            id = "discovered-service",
            evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
            requiredDiscoveredServices = setOf(discovered),
            supportStatus = CameraSupportStatus.VERIFIED,
            provenance = CameraRuleProvenance("test", "discovered-service"),
            strategies = CameraConnectionStrategies.baseline(emptySet()),
        )

        assertEquals(setOf(discovered), facts.discoveredServices)
        assertTrue(rule.matches(facts))
        assertTrue(
            rule.rejectionReasons(CameraCompatibilityFacts(advertisedServices = setOf(discovered)))
                .contains(CameraRuleRejectionReason.REQUIRED_DISCOVERED_SERVICES),
        )
    }

    @Test
    fun supportedRuleRejectsUnsupportedStrategiesAtConstruction() {
        assertThrows(IllegalArgumentException::class.java) {
            CameraCompatibilityRule(
                id = "invalid-supported",
                evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                family = CameraCompatibilityFamily.RED,
                supportStatus = CameraSupportStatus.VERIFIED,
                provenance = CameraRuleProvenance("test", "invalid"),
                strategies = CameraConnectionStrategies.unsupported(),
            )
        }
    }

    @Test
    fun explicitUnsupportedRuleResolvesWithoutThrowing() {
        val rule = CameraCompatibilityRule(
            id = "explicit-unsupported",
            evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
            family = CameraCompatibilityFamily.X_HALF,
            supportStatus = CameraSupportStatus.UNSUPPORTED,
            provenance = CameraRuleProvenance("unsupported-matrix", "x-half-unverified"),
            strategies = CameraConnectionStrategies.unsupported(),
        )

        val decision = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.X_HALF),
            CameraCompatibilityRegistry(1, 11, listOf(rule)),
        )

        assertEquals(CameraSupportStatus.UNSUPPORTED, decision.plan.supportStatus)
        assertEquals(CameraConnectionStrategies.unsupported(), decision.plan.strategies())
        assertEquals(listOf("explicit-unsupported"), decision.matchedRuleIds)
    }

    @Test
    fun unsupportedRuleWithExecutableStrategiesFailsFast() {
        assertThrows(IllegalArgumentException::class.java) {
            CameraCompatibilityRule(
                id = "invalid-unsupported",
                evidenceTier = CameraCompatibilityEvidenceTier.FAMILY_BASELINE,
                family = CameraCompatibilityFamily.RED,
                supportStatus = CameraSupportStatus.UNSUPPORTED,
                provenance = CameraRuleProvenance("test", "invalid-unsupported"),
                strategies = CameraConnectionStrategies.baseline(emptySet()),
            )
        }
    }

    @Test
    fun genericStrategyMustDeclareItsRequiredFactsExplicitly() {
        val strategies = CameraConnectionStrategies(
            pairing = PairingStrategyID.VERIFIED_IMAGE_TRANSFER,
            activation = ActivationStrategyID.LEGACY_IMAGE_TRANSFER,
            ptpInit = PtpInitStrategyID.VERIFIED_LEGACY_SEQUENCE,
            negotiation = SessionNegotiationStrategyID.NOT_REQUIRED_CURRENT_BASELINE,
            galleryBootstrap = GalleryBootstrapStrategyID.CURRENT_BASELINE,
            initialCatalog = InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES,
            retryPolicy = CameraConnectionRetryPolicy.DEFAULT,
            requiredFacts = emptySet(),
        )

        assertTrue(strategies.requiredFacts.isEmpty())
    }
}

private fun CameraConnectionPlan.strategies() = CameraConnectionStrategies(
    pairingStrategy,
    activationStrategy,
    ptpInitStrategy,
    negotiationStrategy,
    galleryBootstrapStrategy,
    initialCatalogStrategy,
    retryPolicy,
    requiredFacts,
    bleEndpointStrategies,
)
