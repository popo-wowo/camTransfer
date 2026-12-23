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
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.time.LocalDate

data class QuickDownloadSelection(
    val resolution: CameraCatalogResolution,
    val media: List<CameraMediaReference>,
)

class QuickDownloadUseCase(
    private val journal: RuntimeJournal,
    private val today: () -> LocalDate = LocalDate::now,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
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
        val context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(gateway.identity.sessionID.toString()),
            generation = gateway.identity.generation,
            executionState = CameraRuntimeExecutionState.QUICK_QUERYING,
        )
        val correlations = CameraRuntimeCorrelationIDs(
            queryID = CameraRuntimeCorrelationID.of(resolution.query.queryID.toString()),
        )
        telemetry.emitSafely(
            quickEvent(
                event = CameraRuntimeEvent.QUICK_RULE_EVALUATED,
                context = context,
                correlations = correlations,
                requestedCount = resolution.media.size,
            )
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
        telemetry.emitSafely(
            quickEvent(
                event = if (filtered.isEmpty()) {
                    CameraRuntimeEvent.QUICK_NO_MATCH
                } else {
                    CameraRuntimeEvent.QUICK_MATCHED
                },
                context = context,
                correlations = correlations,
                requestedCount = resolution.media.size,
                acceptedCount = filtered.size,
            )
        )
        telemetry.emitSafely(
            quickEvent(
                event = CameraRuntimeEvent.QUICK_ROUTED,
                context = context,
                correlations = correlations,
                requestedCount = resolution.media.size,
                acceptedCount = filtered.size,
            )
        )
        return QuickDownloadSelection(resolution, filtered)
    }

    private fun quickEvent(
        event: CameraRuntimeEvent,
        context: CameraRuntimeTelemetryContext,
        correlations: CameraRuntimeCorrelationIDs,
        requestedCount: Int,
        acceptedCount: Int? = null,
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = context,
        owner = CameraRuntimeOwner.QUICK_DOWNLOAD,
        evidence = CameraRuntimeLogEvidence(
            outcome = if (event == CameraRuntimeEvent.QUICK_NO_MATCH) {
                CameraRuntimeOutcome.SKIPPED
            } else {
                CameraRuntimeOutcome.SUCCESS
            },
            requestedCount = requestedCount,
            acceptedCount = acceptedCount,
        ),
        correlations = correlations,
    )
}
