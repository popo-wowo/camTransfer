package com.camtransfer.runtime.connection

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
    }

    data class IdentityResolved(
        override val planRevision: Int,
        override val ruleId: String,
        val cameraID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.IDENTITY_RESOLVED
    }

    data class PairedOrReconnected(
        override val planRevision: Int,
        override val ruleId: String,
        val cameraID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PAIRED_OR_RECONNECTED
    }

    data class TransferAuthorized(
        override val planRevision: Int,
        override val ruleId: String,
        val authorizationSource: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.TRANSFER_AUTHORIZED
    }

    data class CameraAccessPointReady(
        override val planRevision: Int,
        override val ruleId: String,
        val ssid: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY
    }

    data class WifiBound(
        override val planRevision: Int,
        override val ruleId: String,
        val ssid: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.WIFI_BOUND
    }

    data class PtpTransportConnected(
        override val planRevision: Int,
        override val ruleId: String,
        val host: String,
        val port: Int,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED
    }

    data class PtpInitAcknowledged(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: PtpInitStrategyID,
        val transport: CameraPtpTransport,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED
    }

    data class PtpSessionOpened(
        override val planRevision: Int,
        override val ruleId: String,
        val sessionID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PTP_SESSION_OPENED
    }

    data class FunctionNegotiated(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: SessionNegotiationStrategyID,
        val outcome: CameraNegotiationOutcome,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.FUNCTION_NEGOTIATED
    }

    data class GallerySessionPrepared(
        override val planRevision: Int,
        override val ruleId: String,
        val strategy: GalleryBootstrapStrategyID,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.GALLERY_SESSION_PREPARED
    }

    data class PreparedCameraSession(
        override val planRevision: Int,
        override val ruleId: String,
        val sessionID: String,
    ) : CameraConnectionEvidence {
        override val barrier = CameraConnectionBarrier.PREPARED_CAMERA_SESSION
    }
}

sealed interface CameraNegotiationOutcome {
    data class Required(val evidence: CameraFunctionEvidence) : CameraNegotiationOutcome
    data class NotRequired(val reason: String) : CameraNegotiationOutcome
}

enum class CameraConnectionFailureKind {
    UNSUPPORTED_COMPATIBILITY,
    IDENTITY_MISMATCH,
    PAIRING_REJECTION,
    TRANSPORT,
    PTP_INIT,
    NEGOTIATION,
    GALLERY_BOOTSTRAP,
    TIMEOUT,
    CANCELLED,
    STALE_GENERATION,
    CLEANUP,
}

data class CameraConnectionFailure(
    val kind: CameraConnectionFailureKind,
    val barrier: CameraConnectionBarrier,
    val detail: String,
) {
    init {
        require(detail.isNotBlank()) { "failure detail must not be blank" }
    }
}
