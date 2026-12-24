package com.camtransfer.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraVendorBleProtocolSelectionTest {
    @Test
    fun unreadableProbeKeepsProbeEvidenceUnknownWhileUniqueModernServiceRemainsSelectable() {
        val facts = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                CameraVendorBleProfile.MODERN_PAIR_SERVICE to setOf(
                    CameraVendorBleProfile.IDENTIFIER_CHAR,
                ),
            ),
        )

        assertEquals(CameraVendorBleProtocolSelection.UNKNOWN, facts.protocolSelection)
        assertNull(facts.protocolProbeCharacteristic)
        assertNull(facts.protocolProbeValue)
        assertEquals(
            CameraVendorBleProtocolSelection.MODERN,
            selectPairingProtocol(facts.services, facts.protocolSelection),
        )
    }

    @Test
    fun unreadableProbeKeepsUniqueLegacyServiceSelectable() {
        val facts = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                CameraVendorBleProfile.LEGACY_PAIR_SERVICE to setOf(
                    CameraVendorBleProfile.IDENTIFIER_CHAR,
                ),
            ),
        )

        assertEquals(CameraVendorBleProtocolSelection.UNKNOWN, facts.protocolSelection)
        assertEquals(
            CameraVendorBleProtocolSelection.LEGACY,
            selectPairingProtocol(facts.services, facts.protocolSelection),
        )
    }

    @Test
    fun bothPairingServicesRemainAmbiguousAndDoNotSelectAWriteRoute() {
        val services = setOf(
            CameraVendorBleProfile.MODERN_PAIR_SERVICE,
            CameraVendorBleProfile.LEGACY_PAIR_SERVICE,
        )

        assertEquals(
            CameraVendorBleProtocolSelection.UNKNOWN,
            selectPairingProtocol(services, CameraVendorBleProtocolSelection.UNKNOWN),
        )
    }

    @Test
    fun readableProbeIsTheOnlySourceThatAssignsCompatibilityFamily() {
        val facts = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                CameraVendorBleProfile.MODERN_PAIR_SERVICE to emptySet(),
            ),
        )

        assertEquals(CameraVendorBleProtocolSelection.UNKNOWN, facts.protocolSelection)
        assertNull(facts.compatibilityFamily)
    }
}
