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
    val planRevision: Int
    val ruleId: String

    data class Observed(
        override val planRevision: Int,
        override val ruleId: String,
        val description: String,
    ) : CameraConnectionEvidence

    data class NotRequired(
        override val planRevision: Int,
        override val ruleId: String,
        val reason: String,
    ) : CameraConnectionEvidence
}

data class CameraConnectionFailure(
    val barrier: CameraConnectionBarrier,
    val reason: String,
    val isCleanup: Boolean = false,
) {
    init {
        require(reason.isNotBlank()) { "failure reason must not be blank" }
    }
}
