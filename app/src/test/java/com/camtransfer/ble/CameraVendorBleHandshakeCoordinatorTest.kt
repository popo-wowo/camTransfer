package com.camtransfer.ble

import java.util.UUID
import com.camtransfer.runtime.connection.CameraCompatibilityFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorBleHandshakeCoordinatorTest {

    @Test
    fun discoveredGattFactsPreserveExactServiceAndCharacteristicIdentity() {
        val service = UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")
        val characteristic = UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")

        val facts = CameraVendorBleGattFacts.from(
            mapOf(service to setOf(characteristic)),
        )

        assertEquals(setOf(service), facts.services)
        assertEquals(setOf(characteristic), facts.characteristics)
        assertEquals(CameraVendorBleProfileType.MODERN_TOKEN, facts.profile)
        assertEquals(null, facts.protocolProbeCharacteristic)
    }

    @Test
    fun discoveredGattFactsCarryDeviceInformationAndDeriveFamilyFromProtocolFlag() {
        val facts = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                CameraVendorBleProfile.MODERN_PAIR_SERVICE to setOf(
                    CameraVendorBleProfile.SECURE_STATUS_CHAR,
                ),
            ),
            metadata = CameraVendorBleGattMetadata(
                modelName = "X-CAMERA",
                firmwareVersion = "1.23",
            ),
            protocolProbeValue = byteArrayOf(0x10),
        )

        assertEquals("X-CAMERA", facts.modelName)
        assertEquals("1.23", facts.firmwareVersion)
        assertEquals(CameraCompatibilityFamily.RED, facts.compatibilityFamily)

        val legacy = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE to emptySet()),
            protocolProbeValue = byteArrayOf(0x00),
        )
        assertEquals(CameraCompatibilityFamily.LEGACY, legacy.compatibilityFamily)

        val unknown = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                UUID.randomUUID() to setOf(UUID.randomUUID()),
            ),
            metadata = CameraVendorBleGattMetadata(modelName = "X-CAMERA", firmwareVersion = "1.23"),
        )
        assertEquals(null, unknown.compatibilityFamily)
    }

    @Test
    fun discoveredGattFactsRetainAllRuntimeProtocolProbeObservations() {
        val values = mapOf(
            CameraVendorBleProfile.IDENTIFIER_CHAR to byteArrayOf(0x10),
            CameraVendorBleProfile.AP_STATE_CHAR to byteArrayOf(0x00),
            CameraVendorBleProfile.TRANSFER_STATE_CHAR to byteArrayOf(0x10),
        )
        val facts = CameraVendorBleGattFacts.from(
            characteristicsByService = mapOf(
                CameraVendorBleProfile.MODERN_PAIR_SERVICE to values.keys,
            ),
            protocolProbeValues = values,
        )

        assertEquals(CameraVendorBleProtocolSelection.MODERN, facts.protocolSelection)
        assertEquals(values.keys, facts.protocolProbeValues.keys)
        assertEquals(0x00, facts.protocolProbeValues[CameraVendorBleProfile.AP_STATE_CHAR]!![0].toInt())
    }

    @Test
    fun writeOnlyProtocolProbeFallsBackToSingleDiscoveredPairingService() {
        assertEquals(
            CameraVendorBleProtocolSelection.MODERN,
            selectPairingProtocol(
                serviceUuids = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                observed = CameraVendorBleProtocolSelection.UNKNOWN,
            ),
        )
        assertEquals(
            CameraVendorBleProtocolSelection.UNKNOWN,
            selectPairingProtocol(
                serviceUuids = setOf(
                    CameraVendorBleProfile.MODERN_PAIR_SERVICE,
                    CameraVendorBleProfile.LEGACY_PAIR_SERVICE,
                ),
                observed = CameraVendorBleProtocolSelection.UNKNOWN,
            ),
        )
    }

    @Test
    fun handshakeWaitsForMetadataReadToFinish() {
        val coordinator = CameraVendorBleHandshakeCoordinator()
        coordinator.registerServiceForCharacteristicDiscovery("91F1")
        coordinator.registerServiceForCharacteristicDiscovery("180A")

        coordinator.completeCharacteristicDiscovery("91F1")
        coordinator.registerMetadataRead("2A25")

        assertFalse(coordinator.canStartHandshake(hasIdentifierCharacteristic = true))

        coordinator.completeCharacteristicDiscovery("180A")
        assertFalse(coordinator.canStartHandshake(hasIdentifierCharacteristic = true))

        coordinator.completeMetadataRead("2A25")
        assertTrue(coordinator.canStartHandshake(hasIdentifierCharacteristic = true))
    }

    @Test
    fun handshakeDoesNotRestartAfterBeginning() {
        val coordinator = CameraVendorBleHandshakeCoordinator()
        coordinator.registerServiceForCharacteristicDiscovery("91F1")
        coordinator.completeCharacteristicDiscovery("91F1")

        assertTrue(coordinator.canStartHandshake(hasIdentifierCharacteristic = true))

        coordinator.markHandshakeStarted()
        assertFalse(coordinator.canStartHandshake(hasIdentifierCharacteristic = true))
    }

    @Test
    fun secureHandshakeWaitsForAllServicesBeforeWritingConnectedDeviceName() {
        val coordinator = CameraVendorBleHandshakeCoordinator()
        coordinator.registerServiceForCharacteristicDiscovery("123D8F06-62A1-4935-9322-833C531EE225")
        coordinator.registerServiceForCharacteristicDiscovery("4E941240-D01D-46B9-A5EA-67636806830B")

        coordinator.completeCharacteristicDiscovery("123D8F06-62A1-4935-9322-833C531EE225")

        assertFalse(
            coordinator.canStartSecureHandshake(
                hasConnectedDeviceNameCharacteristic = true,
                hasConnectedDeviceIdentificationCharacteristic = true,
            )
        )

        coordinator.completeCharacteristicDiscovery("4E941240-D01D-46B9-A5EA-67636806830B")

        assertTrue(
            coordinator.canStartSecureHandshake(
                hasConnectedDeviceNameCharacteristic = true,
                hasConnectedDeviceIdentificationCharacteristic = true,
            )
        )
    }

    @Test
    fun secureHandshakeWaitsForNotificationSubscriptionsBeforeWritingConnectedDeviceName() {
        val coordinator = CameraVendorBleHandshakeCoordinator()
        coordinator.registerNotificationSubscription("A68E3F66-0FCC-4395-8D4C-AA980B5877FA")

        assertFalse(
            coordinator.canStartSecureHandshake(
                hasConnectedDeviceNameCharacteristic = true,
                hasConnectedDeviceIdentificationCharacteristic = true,
            )
        )

        coordinator.completeNotificationSubscription("A68E3F66-0FCC-4395-8D4C-AA980B5877FA")

        assertTrue(
            coordinator.canStartSecureHandshake(
                hasConnectedDeviceNameCharacteristic = true,
                hasConnectedDeviceIdentificationCharacteristic = true,
            )
        )
    }
}
