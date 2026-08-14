package com.camtransfer.quickdownload

import com.camtransfer.catalog.CameraCatalogResolution
import com.camtransfer.catalog.CameraCatalogRuntime
import com.camtransfer.catalog.CameraDownloadScope
import com.camtransfer.catalog.CameraMediaFilterCandidate
import com.camtransfer.catalog.CameraMediaFilterEngine
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CatalogCandidateKind
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.persistence.RuntimeJournal
import java.time.LocalDate

data class QuickDownloadSelection(
    val resolution: CameraCatalogResolution,
    val media: List<CameraMediaReference>,
)

class QuickDownloadUseCase(
    private val journal: RuntimeJournal,
    private val today: () -> LocalDate = LocalDate::now,
) {
    suspend fun select(
        catalogRuntime: CameraCatalogRuntime,
        gateway: CatalogMediaGateway,
        rule: CameraMediaFilterRule,
        queryFingerprint: String,
    ): QuickDownloadSelection {
        val resolution = catalogRuntime.query(
            gateway,
            queryFingerprint,
            CatalogCandidateKind.EPHEMERAL,
        )
        val downloadedKeys = if (rule.downloadScope == CameraDownloadScope.NOT_DOWNLOADED) {
            resolution.media.mapNotNull { media ->
                DownloadRecoveryPolicy.stableMediaKey(media.identity)?.takeIf { key ->
                    journal.downloadedMedia(gateway.identity.cameraID, key) != null
                }
            }.toSet()
        } else {
            emptySet()
        }
        val filtered = CameraMediaFilterEngine.filter(
            candidates = resolution.media.map { media ->
                CameraMediaFilterCandidate(
                    value = media,
                    formats = CameraMediaFilterEngine.resolvedFormat(
                        media.identity.format,
                        media.identity.filename,
                    ) + media.formatHints.mapNotNull {
                        when (it) {
                            CameraFileFormatHint.JPG -> com.camtransfer.catalog.CameraMediaFormat.JPG
                            CameraFileFormatHint.HEIF -> com.camtransfer.catalog.CameraMediaFormat.HEIF
                            CameraFileFormatHint.RAW,
                            CameraFileFormatHint.EXTENDED_STILL_CANDIDATE -> com.camtransfer.catalog.CameraMediaFormat.RAW
                            CameraFileFormatHint.VIDEO -> com.camtransfer.catalog.CameraMediaFormat.VIDEO
                        }
                    },
                    captureDate = media.identity.captureDate,
                    stableMediaKey = DownloadRecoveryPolicy.stableMediaKey(media.identity),
                )
            },
            rule = rule,
            downloadedStableKeys = downloadedKeys,
            today = today(),
        )
        return QuickDownloadSelection(resolution, filtered)
    }
}
