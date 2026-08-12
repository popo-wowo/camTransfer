package com.camtransfer.catalog

import com.camtransfer.protocol.PtpObjectFormat
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraMediaFilterEngineTest {
    private val today = LocalDate.of(2026, 8, 13)

    @Test
    fun filtersByResolvedFormatAndInclusiveNormalizedDateRange() {
        val candidates = listOf(
            candidate("jpg-in-range", CameraMediaFormat.JPG, "20260812T100000", "jpg"),
            candidate("raw-in-range", CameraMediaFormat.RAW, "20260811T100000", "raw"),
            candidate("jpg-outside", CameraMediaFormat.JPG, "20260810T100000", "old"),
        )

        val filtered = CameraMediaFilterEngine.filter(
            candidates = candidates,
            rule = CameraMediaFilterRule(
                formats = setOf(CameraMediaFormat.JPG),
                date = CameraMediaDateFilter.Range(
                    start = LocalDate.of(2026, 8, 12),
                    end = LocalDate.of(2026, 8, 11),
                ),
            ),
            downloadedStableKeys = emptySet(),
            today = today,
        )

        assertEquals(listOf("jpg-in-range"), filtered)
    }

    @Test
    fun notDownloadedKeepsSessionOnlyCandidateBecauseNullStableKeyHasNoPersistedDownloadEvidence() {
        val filtered = CameraMediaFilterEngine.filter(
            candidates = listOf(
                candidate("downloaded", CameraMediaFormat.JPG, "20260813T100000", "done"),
                candidate("new", CameraMediaFormat.JPG, "20260813T110000", "new"),
                candidate("session-only", CameraMediaFormat.JPG, "20260813T120000", null),
            ),
            rule = CameraMediaFilterRule(downloadScope = CameraDownloadScope.NOT_DOWNLOADED),
            downloadedStableKeys = setOf("done"),
            today = today,
        )

        assertEquals(listOf("new", "session-only"), filtered)
    }

    @Test
    fun resolvesSupportedCameraFormatsAndFilenameFallbacks() {
        assertEquals(
            setOf(CameraMediaFormat.JPG),
            CameraMediaFilterEngine.resolvedFormat(PtpObjectFormat.UNDEFINED, "DSCF0001.JPG"),
        )
        assertEquals(
            setOf(CameraMediaFormat.HEIF),
            CameraMediaFilterEngine.resolvedFormat(PtpObjectFormat.HEIF, "DSCF0002"),
        )
        assertEquals(
            setOf(CameraMediaFormat.RAW),
            CameraMediaFilterEngine.resolvedFormat(PtpObjectFormat.UNDEFINED, "DSCF0003.RAF"),
        )
        assertEquals(
            setOf(CameraMediaFormat.VIDEO),
            CameraMediaFilterEngine.resolvedFormat(PtpObjectFormat.UNDEFINED, "DSCF0004.MOV"),
        )
    }

    private fun candidate(
        value: String,
        format: CameraMediaFormat,
        captureDate: String,
        stableMediaKey: String?,
    ) = CameraMediaFilterCandidate(
        value = value,
        formats = setOf(format),
        captureDate = captureDate,
        stableMediaKey = stableMediaKey,
    )
}
