package com.camtransfer.media

import com.camtransfer.runtime.CameraCatalogQueryIdentity
import com.camtransfer.model.CameraFileFormatHint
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
    val formatHints: Set<CameraFileFormatHint> = emptySet(),
    val metadataResolved: Boolean = true,
)

data class CameraCatalogQuery(
    val identity: CameraCatalogQueryIdentity,
) {
    @Deprecated("Use CameraCatalogQueryIdentity")
    constructor(identity: com.camtransfer.runtime.CameraCatalogIdentity) : this(
        CameraCatalogQueryIdentity(
            cameraID = identity.cameraID,
            sessionID = identity.sessionID,
            queryID = identity.snapshotID,
            queryFingerprint = "legacy-query",
        ),
    )

    val fingerprint: String get() = identity.queryFingerprint
}

data class CameraCatalogSnapshot(
    val identity: CameraCatalogQueryIdentity,
    val media: List<CameraMediaReference>,
) {
    @Deprecated("Use CameraCatalogQueryIdentity")
    constructor(
        identity: com.camtransfer.runtime.CameraCatalogIdentity,
        media: List<CameraMediaReference>,
    ) : this(
        CameraCatalogQueryIdentity(
            cameraID = identity.cameraID,
            sessionID = identity.sessionID,
            queryID = identity.snapshotID,
            queryFingerprint = "legacy-query",
        ),
        media,
    )
}

data class CameraObjectDetails(
    val filename: String,
    val size: Long,
    val format: Int? = null,
    val captureDate: String? = null,
    val formatHints: Set<CameraFileFormatHint> = emptySet(),
)
