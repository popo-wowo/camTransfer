package com.camtransfer.runtime

import java.util.UUID

enum class CameraTransportKind {
    WIFI_PTP,
    USB_MTP,
}

data class CameraSessionIdentity(
    val sessionID: UUID,
    val cameraID: String,
    val transport: CameraTransportKind,
    val generation: Long,
) {
    init {
        require(cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(generation > 0) { "generation must be positive" }
    }
}

data class CameraSessionFence(
    val sessionID: UUID,
    val generation: Long,
) {
    init {
        require(generation > 0) { "generation must be positive" }
    }

    companion object {
        fun from(identity: CameraSessionIdentity): CameraSessionFence =
            CameraSessionFence(identity.sessionID, identity.generation)
    }
}

data class CameraRuntimeFailure(
    val code: String,
    val message: String,
    val session: CameraSessionIdentity? = null,
) {
    init {
        require(code.isNotBlank()) { "code must not be blank" }
        require(message.isNotBlank()) { "message must not be blank" }
    }
}

data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val catalogGeneration: Long,
    val snapshotID: UUID,
) {
    init {
        require(cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(catalogGeneration > 0) { "catalogGeneration must be positive" }
    }

    @Deprecated("Installed Gallery identity no longer contains query identity")
    constructor(
        cameraID: String,
        sessionID: UUID,
        catalogGeneration: Long,
        snapshotID: UUID,
        @Suppress("UNUSED_PARAMETER") queryFingerprint: String,
    ) : this(cameraID, sessionID, catalogGeneration, snapshotID)

    fun belongsTo(session: CameraSessionIdentity): Boolean =
        cameraID == session.cameraID && sessionID == session.sessionID
}

data class CameraCatalogQueryIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val queryID: UUID,
    val queryFingerprint: String,
) {
    init {
        require(cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(queryFingerprint.isNotBlank()) { "queryFingerprint must not be blank" }
    }

    fun belongsTo(session: CameraSessionIdentity): Boolean =
        cameraID == session.cameraID && sessionID == session.sessionID
}
