package com.camtransfer.catalog

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraCatalogQueryIdentity

enum class CatalogCandidateKind {
    AUTHORITATIVE,
    EPHEMERAL,
}

class CameraCatalogResolution internal constructor(
    internal val owner: Any,
    val query: CameraCatalogQueryIdentity,
    val media: List<CameraMediaReference>,
    val kind: CatalogCandidateKind,
)

data class CameraGallerySnapshot(
    val identity: CameraCatalogIdentity,
    val media: List<CameraMediaReference>,
    val resolvedMetadataCount: Int = 0,
    val totalHandles: Int = media.size,
    val failedMetadataCount: Int = 0,
    val metadataComplete: Boolean = resolvedMetadataCount + failedMetadataCount >= totalHandles,
    val metadataRevision: Long = 0,
)
