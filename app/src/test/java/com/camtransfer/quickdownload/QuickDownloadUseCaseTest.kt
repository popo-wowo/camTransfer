package com.camtransfer.quickdownload

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.catalog.CameraCatalogRuntime
import com.camtransfer.catalog.CameraDownloadScope
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CameraMediaFormat
import com.camtransfer.catalog.CatalogCandidateKind
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadedMediaJournalRecord
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QuickDownloadUseCaseTest {
    private lateinit var database: CamTransferDatabase
    private lateinit var journal: RoomRuntimeJournal

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, CamTransferDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomRuntimeJournal(database)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun productionSelectionEmitsRuleMatchAndRoutingTelemetryWithQueryCorrelation() = runBlocking {
        val session = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val catalogRuntime = CameraCatalogRuntime(
            queryIDFactory = { UUID.fromString("00000000-0000-0000-0000-000000000333") },
            telemetry = sink,
        )
        catalogRuntime.beginSession(session)

        QuickDownloadUseCase(journal, telemetry = sink).select(
            catalogRuntime = catalogRuntime,
            gateway = FakeCatalogGateway(session, listOf(media(session, 1, "DSCF0001.JPG", 0x3801))),
            rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
            queryFingerprint = "quick:telemetry",
        )

        assertEquals(
            listOf(
                CameraRuntimeEvent.QUICK_RULE_EVALUATED,
                CameraRuntimeEvent.QUICK_MATCHED,
                CameraRuntimeEvent.QUICK_ROUTED,
            ),
            sink.events.filter { it.event.name.startsWith("QUICK_") }.map { it.event },
        )
        assertTrue(sink.events.filter { it.event.name.startsWith("QUICK_") }.all {
            it.correlations.queryID?.value == "00000000-0000-0000-0000-000000000333"
        })
    }

    @Test
    fun productionSelectionEmitsNoMatchTelemetry() = runBlocking {
        val session = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val catalogRuntime = CameraCatalogRuntime(telemetry = sink)
        catalogRuntime.beginSession(session)

        QuickDownloadUseCase(journal, telemetry = sink).select(
            catalogRuntime,
            FakeCatalogGateway(session, emptyList()),
            CameraMediaFilterRule(),
            "quick:none",
        )

        assertEquals(1, sink.events(CameraRuntimeEvent.QUICK_NO_MATCH).size)
    }

    @Test
    fun telemetryFailureDoesNotChangeProductionSelection() = runBlocking {
        val session = sessionIdentity()
        val catalogRuntime = CameraCatalogRuntime()
        catalogRuntime.beginSession(session)
        val selected = media(session, 1, "DSCF0001.JPG", 0x3801)

        val selection = QuickDownloadUseCase(
            journal,
            telemetry = CameraRuntimeTelemetrySink { throw IllegalStateException("sink unavailable") },
        ).select(
            catalogRuntime,
            FakeCatalogGateway(session, listOf(selected)),
            CameraMediaFilterRule(),
            "quick:sink-failure",
        )

        assertEquals(listOf(selected), selection.media)
    }

    @Test
    fun selectsFromEphemeralCandidateWithoutInstallingGallery() = runBlocking {
        val session = sessionIdentity()
        val catalogRuntime = CameraCatalogRuntime()
        catalogRuntime.beginSession(session)
        val jpg = media(session, 1, "DSCF0001.JPG", 0x3801)
        val raw = media(session, 2, "DSCF0002.RAF", 0xB103)
        val gateway = FakeCatalogGateway(session, listOf(jpg, raw))

        val selection = QuickDownloadUseCase(journal, today = { LocalDate.of(2026, 8, 13) }).select(
            catalogRuntime = catalogRuntime,
            gateway = gateway,
            rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
            queryFingerprint = "quick:test",
        )

        assertEquals(CatalogCandidateKind.EPHEMERAL, selection.resolution.kind)
        assertEquals(listOf(jpg), selection.media)
        assertNull(catalogRuntime.publishedGallery.value)
    }

    @Test
    fun notDownloadedUsesPersistedStableIdentityHistory() = runBlocking {
        val session = sessionIdentity()
        val catalogRuntime = CameraCatalogRuntime()
        catalogRuntime.beginSession(session)
        val downloaded = media(session, 1, "DSCF0001.JPG", 0x3801)
        val fresh = media(session, 2, "DSCF0002.JPG", 0x3801)
        val downloadedKey = requireNotNull(DownloadRecoveryPolicy.stableMediaKey(downloaded.identity))
        journal.recordDownloadedMedia(
            DownloadedMediaJournalRecord(
                cameraID = session.cameraID,
                mediaKey = downloadedKey,
                uri = "content://downloaded/1",
                downloadedAtEpochMillis = 1L,
                eligibleForCrossSessionHistory = true,
            ),
        )

        val selection = QuickDownloadUseCase(journal).select(
            catalogRuntime = catalogRuntime,
            gateway = FakeCatalogGateway(session, listOf(downloaded, fresh)),
            rule = CameraMediaFilterRule(downloadScope = CameraDownloadScope.NOT_DOWNLOADED),
            queryFingerprint = "quick:not-downloaded",
        )

        assertEquals(listOf(fresh), selection.media)
    }

    @Test
    fun selectsJpgFromPlaceholderFormatHintBeforeObjectInfoResolution() = runBlocking {
        val session = sessionIdentity()
        val catalogRuntime = CameraCatalogRuntime()
        catalogRuntime.beginSession(session)
        val hinted = media(session, 1, "0x00000001", 0x3000)
            .copy(formatHints = setOf(CameraFileFormatHint.JPG), metadataResolved = false)

        val selection = QuickDownloadUseCase(journal, today = { LocalDate.of(2026, 8, 13) }).select(
            catalogRuntime = catalogRuntime,
            gateway = FakeCatalogGateway(session, listOf(hinted)),
            rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
            queryFingerprint = "quick:hinted-jpg",
        )

        assertEquals(listOf(hinted), selection.media)
    }

    @Test
    fun jpgPlaceholderHintCanBeSelectedBeforeMetadataResolution() = runBlocking {
        val session = sessionIdentity()
        val placeholder = media(session, 9, "0x00000009", 0x3000).copy(
            identity = media(session, 9, "0x00000009", 0x3000).identity.copy(
                strength = CameraMediaIdentityStrength.SESSION_ONLY,
                size = 0,
            ),
            formatHints = setOf(CameraFileFormatHint.JPG),
            metadataResolved = false,
        )
        val catalogRuntime = CameraCatalogRuntime()
        catalogRuntime.beginSession(session)

        val selection = QuickDownloadUseCase(journal).select(
            catalogRuntime,
            FakeCatalogGateway(session, listOf(placeholder)),
            CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
            "quick:jpg-placeholder",
        )

        assertEquals(listOf(placeholder), selection.media)
    }

    private class FakeCatalogGateway(
        override val identity: CameraSessionIdentity,
        private val media: List<CameraMediaReference>,
    ) : CatalogMediaGateway {
        override val capabilities = CameraMediaCapabilities.wifiPtpDefaults()
        override suspend fun queryCatalog(query: CameraCatalogQuery) =
            CameraCatalogSnapshot(query.identity, media)
    }

    private fun sessionIdentity() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 1,
    )

    private fun media(
        session: CameraSessionIdentity,
        handle: Long,
        filename: String,
        format: Int,
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = session.cameraID,
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = format,
            size = 10,
            captureDate = "20260813T100000",
            filename = filename,
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(session.sessionID, 1, handle),
    )
}
