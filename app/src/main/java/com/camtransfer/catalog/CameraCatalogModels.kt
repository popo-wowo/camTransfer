package com.camtransfer.catalog

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity

enum class CatalogCandidateKind {
    AUTHORITATIVE,
    EPHEMERAL,
}

data class CameraCatalogCandidate(
    val identity: CameraCatalogIdentity,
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
    val snapshotRevision: Int = 0,
)
