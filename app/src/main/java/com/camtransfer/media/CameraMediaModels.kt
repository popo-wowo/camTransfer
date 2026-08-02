package com.camtransfer.media

import com.camtransfer.runtime.CameraCatalogIdentity
import java.util.UUID

data class CameraMediaCapabilities(
    val supportsRaw: Boolean,
    val supportsHeif: Boolean,
    val supportsVideo: Boolean,
    val supportsCompressedDownload: Boolean,
    val supportsHighDefinitionPreview: Boolean,
    val supportsStreamingWrite: Boolean,
    val supportsResumableRead: Boolean,
) {
    companion object {
        fun wifiPtpDefaults(): CameraMediaCapabilities = CameraMediaCapabilities(
            supportsRaw = true,
            supportsHeif = true,
            supportsVideo = true,
            supportsCompressedDownload = true,
            supportsHighDefinitionPreview = true,
            supportsStreamingWrite = true,
            supportsResumableRead = false,
        )
    }
}

enum class CameraMediaIdentityStrength {
    PERSISTENT_UID,
    STORAGE_PATH_EXACT,
    ATTRIBUTE_CANDIDATE,
    SESSION_ONLY,
}

data class CameraMediaIdentity(
    val cameraID: String,
    val storageIdentity: String?,
    val persistentObjectUID: String?,
    val parentPathFingerprint: String?,
    val format: Int,
    val size: Long,
    val captureDate: String,
    val filename: String,
    val strength: CameraMediaIdentityStrength,
) {
    init {
        require(cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(size >= 0) { "media size must not be negative" }
        require(filename.isNotBlank()) { "filename must not be blank" }
    }
}

data class CameraMediaLocator(
    val sessionID: UUID,
    val storageID: Long,
    val objectHandle: Long,
)

data class CameraMediaReference(
    val identity: CameraMediaIdentity,
    val locator: CameraMediaLocator,
)

data class CameraCatalogQuery(
    val fingerprint: String,
) {
    init {
        require(fingerprint.isNotBlank()) { "catalog query fingerprint must not be blank" }
    }
}

data class CameraCatalogSnapshot(
    val identity: CameraCatalogIdentity,
    val media: List<CameraMediaReference>,
)

data class CameraObjectDetails(
    val filename: String,
    val size: Long,
)
