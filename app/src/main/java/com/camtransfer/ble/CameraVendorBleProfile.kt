package com.camtransfer.ble

import com.camtransfer.runtime.connection.CameraCompatibilityFamily
import java.util.UUID

object CameraVendorBleProfile {
    val LEGACY_REMOTE_ADVERT = UUID.fromString("af854c2e-b214-458e-97e2-912c4ecf2cb8")
    val LEGACY_REFERENCE_APP_ADVERT = UUID.fromString("117c4142-edd4-4c77-8696-dd18eebb770a")
    val MODERN_SECURE_ADVERT = UUID.fromString("a9d2b304-e8d6-4902-8336-352b772d7597")
    val STANDBY_ADVERT = UUID.fromString("731893f9-744e-4899-b7e3-174106ff2b82")

    val LEGACY_PAIR_SERVICE = UUID.fromString("91f1de68-dff6-466e-8b65-ff13b0f16fb8")
    val MODERN_PAIR_SERVICE = UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")

    val DEVICE_NAME_SERVICE = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    val DEVICE_INFO_SERVICE = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")

    val DEVICE_NAME_CHAR = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
    val MODEL_NUMBER_CHAR = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val SERIAL_NUMBER_CHAR = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
    val FIRMWARE_VERSION_CHAR = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    val MANUFACTURER_NAME_CHAR = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")

    val PAIR_TOKEN_CHAR = UUID.fromString("aba356eb-9633-4e60-b73f-f52516dbd671")
    val IDENTIFIER_CHAR = UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")
    val SECURE_STATUS_CHAR = UUID.fromString("f557d96b-8284-4667-8793-b971c1deca2a")
    val CAMERA_WIFI_SSID_CHAR = UUID.fromString("bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4")
    val CAMERA_WIFI_PASSPHRASE_CHAR = UUID.fromString("e809256a-915c-4967-92e8-53b7d4cad213")
    val CAMERA_WIFI_MAC_ADDRESS_CHAR = UUID.fromString("49a12959-dfaa-4eb2-89ce-62548ad948f3")

    val IMAGE_TRANSFER_SETTING_CHAR = UUID.fromString("caedb497-83bf-482c-91ef-91cf6f1216ff")
    val IMAGE_TRANSFER_SETTING_EX_CHAR = UUID.fromString("98934b2c-756c-4632-aa2f-dcba1bfec824")
    val IMAGE_RESIZE_SETTING_CHAR = UUID.fromString("82a9f452-c5ce-4ef5-8203-3fc9a47f8171")
    val LAUNCH_REQUEST_CHAR = UUID.fromString("600655e6-3637-42f1-8fb2-44efc5c63b13")
    val AP_STATE_CHAR = UUID.fromString("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
    val TRANSFER_STATE_CHAR = UUID.fromString("bd17ba04-b76b-4892-a545-b73ba1f74dae")

    /** Fujirama reads these runtime state channels and inspects bit 4 when present. */
    val PROTOCOL_FLAG_PROBE_CHARS = linkedSetOf(
        IDENTIFIER_CHAR,
        LAUNCH_REQUEST_CHAR,
        AP_STATE_CHAR,
        TRANSFER_STATE_CHAR,
        CAMERA_WIFI_SSID_CHAR,
    )

    val CAMERA_VENDOR_ADVERT_UUIDS = setOf(
        LEGACY_REMOTE_ADVERT, LEGACY_REFERENCE_APP_ADVERT,
        MODERN_SECURE_ADVERT, STANDBY_ADVERT
    )
}

enum class CameraVendorBleProfileType {
    LEGACY_BASIC, MODERN_TOKEN, MODERN_SECURE, UNKNOWN
}

enum class CameraVendorBleProtocolSelection {
    LEGACY,
    MODERN,
    UNKNOWN,
}

/**
 * Chooses the pairing-service route from observed protocol evidence.
 *
 * A readable protocol probe wins. If no probe can be read, a single discovered
 * pairing service remains usable transport evidence. The result stays UNKNOWN
 * when both routes are present or neither route is present.
 */
internal fun selectPairingProtocol(
    serviceUuids: Set<UUID>,
    observed: CameraVendorBleProtocolSelection,
): CameraVendorBleProtocolSelection {
    if (observed != CameraVendorBleProtocolSelection.UNKNOWN) return observed
    return when {
        CameraVendorBleProfile.MODERN_PAIR_SERVICE in serviceUuids &&
            CameraVendorBleProfile.LEGACY_PAIR_SERVICE !in serviceUuids ->
            CameraVendorBleProtocolSelection.MODERN
        CameraVendorBleProfile.LEGACY_PAIR_SERVICE in serviceUuids &&
            CameraVendorBleProfile.MODERN_PAIR_SERVICE !in serviceUuids ->
            CameraVendorBleProtocolSelection.LEGACY
        else -> CameraVendorBleProtocolSelection.UNKNOWN
    }
}

data class CameraVendorBleGattFacts(
    val services: Set<UUID>,
    val characteristics: Set<UUID>,
    val profile: CameraVendorBleProfileType,
    val advertisedServices: Set<UUID> = emptySet(),
    val modelName: String? = null,
    val firmwareVersion: String? = null,
    val protocolProbeCharacteristic: UUID? = null,
    val protocolProbeValue: ByteArray? = null,
    val protocolProbeValues: Map<UUID, ByteArray> = emptyMap(),
    val protocolSelection: CameraVendorBleProtocolSelection = CameraVendorBleProtocolSelection.UNKNOWN,
    val compatibilityFamily: CameraCompatibilityFamily? = null,
) {
    companion object {
        fun from(
            characteristicsByService: Map<UUID, Set<UUID>>,
            advertisedServices: Set<UUID> = emptySet(),
            metadata: CameraVendorBleGattMetadata = CameraVendorBleGattMetadata(),
            protocolProbeValue: ByteArray? = null,
            protocolProbeValues: Map<UUID, ByteArray> = emptyMap(),
        ): CameraVendorBleGattFacts {
            val services = characteristicsByService.keys.toSet()
            val characteristics = characteristicsByService.values.flatten().toSet()
            val observedProbeValues = protocolProbeValues.toMutableMap().also {
                if (protocolProbeValue != null && CameraVendorBleProfile.IDENTIFIER_CHAR !in it) {
                    it[CameraVendorBleProfile.IDENTIFIER_CHAR] = protocolProbeValue
                }
            }
            val primaryProbe = observedProbeValues[CameraVendorBleProfile.IDENTIFIER_CHAR]
            val protocolSelection = primaryProbe?.let { value ->
                if (value.isEmpty()) CameraVendorBleProtocolSelection.UNKNOWN
                else if ((value[0].toInt() and (1 shl 4)) != 0) {
                    CameraVendorBleProtocolSelection.MODERN
                } else {
                    CameraVendorBleProtocolSelection.LEGACY
                }
            } ?: CameraVendorBleProtocolSelection.UNKNOWN
            val profile = when (protocolSelection) {
                CameraVendorBleProtocolSelection.LEGACY -> CameraVendorBleProfileType.LEGACY_BASIC
                CameraVendorBleProtocolSelection.MODERN -> if (
                    CameraVendorBleProfile.SECURE_STATUS_CHAR in characteristics
                ) CameraVendorBleProfileType.MODERN_SECURE else CameraVendorBleProfileType.MODERN_TOKEN
                CameraVendorBleProtocolSelection.UNKNOWN -> when {
                    CameraVendorBleProfile.MODERN_PAIR_SERVICE in services &&
                        CameraVendorBleProfile.SECURE_STATUS_CHAR in characteristics ->
                        CameraVendorBleProfileType.MODERN_SECURE
                    CameraVendorBleProfile.MODERN_PAIR_SERVICE in services ->
                        CameraVendorBleProfileType.MODERN_TOKEN
                    CameraVendorBleProfile.LEGACY_PAIR_SERVICE in services ->
                        CameraVendorBleProfileType.LEGACY_BASIC
                    else -> CameraVendorBleProfileType.UNKNOWN
                }
            }
            // Advertisement and GATT profile identify candidates. The protocol
            // flag is the only source used to assign the compatibility family.
            val compatibilityFamily = when (protocolSelection) {
                CameraVendorBleProtocolSelection.LEGACY -> CameraCompatibilityFamily.LEGACY
                CameraVendorBleProtocolSelection.MODERN -> CameraCompatibilityFamily.RED
                CameraVendorBleProtocolSelection.UNKNOWN -> null
            }
            return CameraVendorBleGattFacts(
                services = services,
                characteristics = characteristics,
                profile = profile,
                advertisedServices = advertisedServices.toSet(),
                modelName = metadata.modelName,
                firmwareVersion = metadata.firmwareVersion,
                protocolProbeCharacteristic = primaryProbe?.let { CameraVendorBleProfile.IDENTIFIER_CHAR },
                protocolProbeValue = primaryProbe?.copyOf(),
                protocolProbeValues = observedProbeValues.mapValues { (_, value) -> value.copyOf() },
                protocolSelection = protocolSelection,
                compatibilityFamily = compatibilityFamily,
            )
        }
    }
}

data class CameraVendorBleGattMetadata(
    val modelName: String? = null,
    val firmwareVersion: String? = null,
)
