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

data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val catalogGeneration: Long,
    val snapshotID: UUID,
    val queryFingerprint: String,
) {
    init {
        require(cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(catalogGeneration > 0) { "catalogGeneration must be positive" }
        require(queryFingerprint.isNotBlank()) { "queryFingerprint must not be blank" }
    }

    fun belongsTo(session: CameraSessionIdentity): Boolean =
        cameraID == session.cameraID && sessionID == session.sessionID
}
