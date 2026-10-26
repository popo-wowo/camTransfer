package com.camtransfer.runtime.connection

import java.util.UUID

enum class CameraConnectionBarrier {
    DISCOVERING,
    IDENTITY_RESOLVED,
    PAIRED_OR_RECONNECTED,
    TRANSFER_AUTHORIZED,
    CAMERA_ACCESS_POINT_READY,
    WIFI_BOUND,
    PTP_TRANSPORT_CONNECTED,
    PTP_INIT_ACKNOWLEDGED,
    PTP_SESSION_OPENED,
    FUNCTION_NEGOTIATED,
    GALLERY_SESSION_PREPARED,
    PREPARED_CAMERA_SESSION,
}

data class CameraBleEndpointEvidence(val endpointDigest: String) {
    init {
        require(endpointDigest.isNotBlank()) { "BLE endpoint digest must not be blank" }
    }
}

sealed interface CameraCompatibilityFamilyEvidence {
    data class Known(
        val family: CameraCompatibilityFamily,
        val source: String,
    ) : CameraCompatibilityFamilyEvidence {
        init {
            require(source.isNotBlank()) { "compatibility family source must not be blank" }
        }
    }

    data class ExplicitUnknown(val reason: String) : CameraCompatibilityFamilyEvidence {
        init {
            require(reason.isNotBlank()) { "unknown family reason must not be blank" }
        }
    }
}

sealed interface CameraTransferAuthorizationEvidence {
    data class CredentialReference(
        val source: String,
        val referenceDigest: String,
    ) : CameraTransferAuthorizationEvidence {
        init {
            require(source.isNotBlank()) { "credential source must not be blank" }
            require(referenceDigest.matches(Regex("sha256:[0-9a-fA-F]{64}"))) {
                "credential evidence must contain only a SHA-256 reference"
            }
        }
    }

    data class EquivalentAuthorization(val proofType: String) : CameraTransferAuthorizationEvidence {
        init {
            require(proofType.isNotBlank()) { "authorization proof type must not be blank" }
        }
    }
}

enum class CameraAccessPointTransferState {
    READY_TO_JOIN_WIFI,
}

data class CameraTargetNetworkEvidence(
    val networkHandleDigest: String,
    val socketBoundToTargetNetwork: Boolean,
) {
    init {
        require(networkHandleDigest.isNotBlank()) { "network handle digest must not be blank" }
    }
}

sealed interface CameraPairingPersistenceEvidence {
    val recordDigest: String

    data class RememberedRecordVerified(
        override val recordDigest: String,
    ) : CameraPairingPersistenceEvidence {
        init {
            require(recordDigest.isNotBlank()) { "remembered pairing record digest must not be blank" }
        }
    }

    data class FirstPairingPersisted(
        override val recordDigest: String,
    ) : CameraPairingPersistenceEvidence {
        init {
            require(recordDigest.isNotBlank()) { "persisted pairing record digest must not be blank" }
        }
    }
}

sealed interface CameraConnectionEvidence {
    val barrier: CameraConnectionBarrier
    val planRevision: Int
    val ruleId: String

    data class DiscoveryCompleted(
        override val planRevision: Int,
        override val ruleId: String,
        val endpointCount: Int,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.DISCOVERING
        init {
            validateCommon(planRevision, ruleId)
            require(endpointCount >= 0) { "endpoint count must not be negative" }
        }
    }

    data class IdentityResolved(
        override val planRevision: Int,
        override val ruleId: String,
        val cameraID: String,
        val bleEndpoint: CameraBleEndpointEvidence,
        val compatibilityFamily: CameraCompatibilityFamilyEvidence,
        val identityKind: CameraResolvedIdentityKind = CameraResolvedIdentityKind.CANONICAL,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.IDENTITY_RESOLVED
        init {
            validateCommon(planRevision, ruleId)
            require(cameraID.isNotBlank()) { "camera ID must not be blank" }
        }
    }

    @ConsistentCopyVisibility
    data class PairedOrReconnected private constructor(
        override val planRevision: Int,
        override val ruleId: String,
        val gattIdentity: String,
        val targetRecordIdentity: String,
        val persistence: CameraPairingPersistenceEvidence,
        val discoveredServices: Set<UUID>,
        val discoveredCharacteristics: Set<UUID>,
        val advertisedServices: Set<UUID>,
        val compatibilityFamily: CameraCompatibilityFamily?,
        val modelName: String?,
        val firmwareVersion: String?,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PAIRED_OR_RECONNECTED
        init {
            validateCommon(planRevision, ruleId)
            require(gattIdentity.isNotBlank()) { "GATT identity must not be blank" }
            require(targetRecordIdentity.isNotBlank()) { "target record identity must not be blank" }
            require(gattIdentity == targetRecordIdentity) { "GATT identity must match target record" }
            require(discoveredServices.isNotEmpty()) { "discovered services must not be empty" }
            require(discoveredCharacteristics.isNotEmpty()) { "discovered characteristics must not be empty" }
        }

        companion object {
            operator fun invoke(
                planRevision: Int,
                ruleId: String,
                gattIdentity: String,
                targetRecordIdentity: String,
                persistence: CameraPairingPersistenceEvidence,
                discoveredServices: Set<UUID>,
                discoveredCharacteristics: Set<UUID>,
                advertisedServices: Set<UUID> = emptySet(),
                compatibilityFamily: CameraCompatibilityFamily? = null,
                modelName: String? = null,
                firmwareVersion: String? = null,
            ) = PairedOrReconnected(
                planRevision,
                ruleId,
                gattIdentity,
                targetRecordIdentity,
                persistence,
                discoveredServices.toSet(),
                discoveredCharacteristics.toSet(),
                advertisedServices.toSet(),
                compatibilityFamily,
                modelName,
                firmwareVersion,
            )
        }
    }

    data class TransferAuthorized(
        override val planRevision: Int,
        override val ruleId: String,
        val authorization: CameraTransferAuthorizationEvidence,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.TRANSFER_AUTHORIZED
        init { validateCommon(planRevision, ruleId) }
    }

    data class CameraAccessPointReady(
        override val planRevision: Int,
        override val ruleId: String,
        val activationAcknowledged: Boolean,
        val state: CameraAccessPointTransferState,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY
        init {
            validateCommon(planRevision, ruleId)
            require(activationAcknowledged) { "camera access point requires activation acknowledgement" }
        }
    }

    data class WifiBound(
        override val planRevision: Int,
        override val ruleId: String,
        val ssid: String,
        val bssid: String?,
        val network: CameraTargetNetworkEvidence,
        val routeAddress: String,
        val routeMatchesCamera: Boolean,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.WIFI_BOUND
        init {
            validateCommon(planRevision, ruleId)
            require(ssid.isNotBlank()) { "SSID must not be blank" }
            require(bssid == null || bssid.isNotBlank()) { "BSSID digest must not be blank" }
            require(routeAddress.isNotBlank()) { "route address must not be blank" }
            require(routeMatchesCamera) { "route must match target camera" }
        }
    }

    data class PtpTransportConnected(
        override val planRevision: Int,
        override val ruleId: String,
        val host: String,
        val port: Int,
        val network: CameraTargetNetworkEvidence,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED
        init {
            validateCommon(planRevision, ruleId)
            require(host.isNotBlank()) { "PTP host must not be blank" }
            require(port in 1..65_535) { "PTP port must be valid" }
            require(network.socketBoundToTargetNetwork) { "PTP socket must be bound to target Network" }
        }
    }

    data class PtpInitAcknowledged(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: PtpInitStrategyID,
        val transport: CameraPtpTransport,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED
        init { validateCommon(planRevision, ruleId) }
    }

    data class PtpSessionOpened(
        override val planRevision: Int,
        override val ruleId: String,
        val sessionID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_SESSION_OPENED
        init {
            validateCommon(planRevision, ruleId)
            require(sessionID.isNotBlank()) { "PTP session ID must not be blank" }
        }
    }

    data class FunctionNegotiated(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: SessionNegotiationStrategyID,
        val outcome: CameraNegotiationOutcome,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.FUNCTION_NEGOTIATED
        init { validateCommon(planRevision, ruleId) }
    }

    data class GallerySessionPrepared(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: GalleryBootstrapStrategyID,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.GALLERY_SESSION_PREPARED
        init { validateCommon(planRevision, ruleId) }
    }

    data class PreparedCameraSession(
        override val planRevision: Int,
        override val ruleId: String,
        val sessionID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PREPARED_CAMERA_SESSION
        init {
            validateCommon(planRevision, ruleId)
            require(sessionID.isNotBlank()) { "prepared session ID must not be blank" }
        }
    }
}

enum class CameraResolvedIdentityKind {
    CANONICAL,
    PROVISIONAL_FROM_PAIRING_RECORD,
}

private fun validateCommon(planRevision: Int, ruleId: String) {
    require(planRevision > 0) { "evidence plan revision must be positive" }
    require(ruleId.isNotBlank()) { "evidence rule ID must not be blank" }
}

sealed interface CameraNegotiationOutcome {
    data class Required(val evidence: CameraFunctionEvidence) : CameraNegotiationOutcome
    data class NotRequired(val reason: String) : CameraNegotiationOutcome {
        init {
            require(reason.isNotBlank()) { "not-required reason must not be blank" }
        }
    }
}

enum class CameraConnectionFailureKind {
    BLE_DISCOVERY_FAILED,
    BLE_CONNECTION_FAILED,
    UNSUPPORTED_COMPATIBILITY,
    IDENTITY_MISMATCH,
    PAIRING_REJECTED,
    TRANSFER_AUTHORIZATION_MISSING,
    CAMERA_ACCESS_POINT_TIMEOUT,
    WIFI_BINDING_FAILED,
    PTP_TRANSPORT_FAILED,
    PTP_INIT_REJECTED,
    SESSION_NEGOTIATION_FAILED,
    GALLERY_BOOTSTRAP_FAILED,
    CATALOG_VALIDATION_FAILED,
    TRANSPORT_LOST,
    CANCELLED,
    CLEANUP_INCOMPLETE,
    TIMEOUT,
    STALE_GENERATION,
}

data class CameraConnectionFailure(
    val kind: CameraConnectionFailureKind,
    val barrier: CameraConnectionBarrier,
    val detail: String,
    val transport: CameraTransportFailureContext? = null,
) {
    init {
        require(detail.isNotBlank()) { "failure detail must not be blank" }
    }
}

data class CameraTransportFailureContext(
    val sessionID: UUID,
    val generation: Long,
    val commandID: UUID?,
    val operation: String,
    val causeKind: String,
    val causeClass: String,
) {
    init {
        require(generation > 0) { "transport failure generation must be positive" }
        require(operation.isNotBlank()) { "transport failure operation must not be blank" }
        require(causeKind.isNotBlank()) { "transport failure cause kind must not be blank" }
        require(causeClass.isNotBlank()) { "transport failure cause class must not be blank" }
    }
}
