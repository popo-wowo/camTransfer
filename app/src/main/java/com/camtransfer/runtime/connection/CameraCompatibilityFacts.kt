package com.camtransfer.runtime.connection

import java.util.UUID

enum class CameraCompatibilityFamily {
    LEGACY,
    RED,
    X_HALF,
}

enum class CameraPtpTransport {
    CAMERA_VENDOR_LEGACY,
    STANDARD_PTP_IP,
}

enum class CameraRequiredCompatibilityFact {
    PAIRING_WRITE_AUTHORIZATION,
    COMPATIBILITY_FAMILY,
    GATT_CAPABILITIES,
    PTP_INIT,
}

enum class CameraPairingAuthorizationFact {
    SATISFIED,
    REQUIRED,
}

data class CameraPtpInitEvidence(
    val strategy: PtpInitStrategyID,
    val transport: CameraPtpTransport,
)

data class CameraFunctionEvidence(
    val functionMode: UInt?,
    val cameraFunctionVersion: UInt?,
    val selectedFunctionVersion: UInt?,
)

class CameraCompatibilityFacts(
    val bootstrap: Boolean = false,
    val pairingAuthorization: CameraPairingAuthorizationFact? = null,
    val compatibilityFamily: CameraCompatibilityFamily? = null,
    val modelName: String? = null,
    val firmwareVersion: String? = null,
    advertisedServices: Set<UUID> = emptySet(),
    discoveredServices: Set<UUID> = emptySet(),
    discoveredCharacteristics: Set<UUID> = emptySet(),
    val successfulInit: CameraPtpInitEvidence? = null,
    val operationTransport: CameraPtpTransport? = null,
    val functionEvidence: CameraFunctionEvidence? = null,
) {
    val advertisedServices: Set<UUID> = advertisedServices.toSet()
    val discoveredServices: Set<UUID> = discoveredServices.toSet()
    val discoveredCharacteristics: Set<UUID> = discoveredCharacteristics.toSet()
}
