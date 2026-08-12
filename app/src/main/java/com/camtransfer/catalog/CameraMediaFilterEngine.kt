package com.camtransfer.catalog

import com.camtransfer.protocol.PtpObjectFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter

enum class CameraMediaFormat {
    JPG,
    HEIF,
    RAW,
    VIDEO,
}

sealed interface CameraMediaDateFilter {
    data object All : CameraMediaDateFilter
    data object Today : CameraMediaDateFilter
    data class SpecificDay(val day: LocalDate) : CameraMediaDateFilter
    data class Range(val start: LocalDate, val end: LocalDate) : CameraMediaDateFilter
}

enum class CameraDownloadScope {
    ALL,
    NOT_DOWNLOADED,
}

data class CameraMediaFilterRule(
    val formats: Set<CameraMediaFormat> = emptySet(),
    val date: CameraMediaDateFilter = CameraMediaDateFilter.All,
    val downloadScope: CameraDownloadScope = CameraDownloadScope.ALL,
)

data class CameraMediaFilterCandidate<T>(
    val value: T,
    val formats: Set<CameraMediaFormat>,
    val captureDate: String,
    val stableMediaKey: String?,
)

object CameraMediaFilterEngine {
    fun <T> filter(
        candidates: List<CameraMediaFilterCandidate<T>>,
        rule: CameraMediaFilterRule,
        downloadedStableKeys: Set<String>,
        today: LocalDate,
    ): List<T> = candidates.filter { candidate ->
        matchesDate(candidate.captureDate, rule.date, today) &&
            (rule.formats.isEmpty() || candidate.formats.any(rule.formats::contains)) &&
            (rule.downloadScope == CameraDownloadScope.ALL ||
                // A null stable key cannot have cross-session persisted download evidence.
                candidate.stableMediaKey == null ||
                candidate.stableMediaKey !in downloadedStableKeys)
    }.map(CameraMediaFilterCandidate<T>::value)

    fun captureDay(captureDate: String): LocalDate? {
        if (captureDate.length < 8) return null
        return runCatching {
            LocalDate.parse(captureDate.take(8), DateTimeFormatter.BASIC_ISO_DATE)
        }.getOrNull()
    }

    fun resolvedFormat(format: Int, filename: String): Set<CameraMediaFormat> {
        val upper = filename.uppercase()
        return when {
            format == PtpObjectFormat.JPEG || upper.endsWith(".JPG") || upper.endsWith(".JPEG") ->
                setOf(CameraMediaFormat.JPG)
            format == PtpObjectFormat.HEIF || upper.endsWith(".HEIF") || upper.endsWith(".HEIC") ||
                upper.endsWith(".HIF") -> setOf(CameraMediaFormat.HEIF)
            format == PtpObjectFormat.CAMERA_VENDOR_RAF ||
                format == PtpObjectFormat.CAMERA_VENDOR_RAF_ALT ||
                upper.endsWith(".RAF") || upper.endsWith(".RAW") -> setOf(CameraMediaFormat.RAW)
            format == PtpObjectFormat.MOV || format == PtpObjectFormat.MP4 ||
                upper.endsWith(".MOV") || upper.endsWith(".MP4") -> setOf(CameraMediaFormat.VIDEO)
            else -> emptySet()
        }
    }

    private fun matchesDate(
        captureDate: String,
        filter: CameraMediaDateFilter,
        today: LocalDate,
    ): Boolean {
        val day = captureDay(captureDate) ?: return filter == CameraMediaDateFilter.All
        return when (filter) {
            CameraMediaDateFilter.All -> true
            CameraMediaDateFilter.Today -> day == today
            is CameraMediaDateFilter.SpecificDay -> day == filter.day
            is CameraMediaDateFilter.Range ->
                day in minOf(filter.start, filter.end)..maxOf(filter.start, filter.end)
        }
    }
}
