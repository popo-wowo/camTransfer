package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCompatibilityRegistryTest {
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
            strategies = CameraConnectionStrategies.baseline(),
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
            strategies = CameraConnectionStrategies.baseline(),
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
            strategies = CameraConnectionStrategies.baseline(),
            requiredAdvertisedServices = mutableServices,
        )
        mutableServices.clear()
        val facts = CameraCompatibilityFacts(operationTransport = CameraPtpTransport.STANDARD_PTP_IP)

        assertEquals(CameraPtpTransport.STANDARD_PTP_IP, facts.operationTransport)
        assertEquals(setOf(service), rule.requiredAdvertisedServices)
    }
}
