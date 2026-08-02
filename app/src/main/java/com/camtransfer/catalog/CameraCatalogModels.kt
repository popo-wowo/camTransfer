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
)
