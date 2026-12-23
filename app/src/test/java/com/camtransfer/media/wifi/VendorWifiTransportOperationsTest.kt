package com.camtransfer.media.wifi

import com.camtransfer.media.ActiveCameraSession
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraTransportTelemetrySource
import com.camtransfer.download.DownloadRecoveryPolicy
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.model.CameraFile
import com.camtransfer.model.ObjectInfo
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.runtime.CameraCatalogQueryIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorWifiTransportOperationsTest {

    @Test
    fun transportAdapterExposesTheInjectedRuntimeSinkAndRealSessionContext() {
        val identity = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
            generation = identity.generation,
            executionState = CameraRuntimeExecutionState.GALLERY_READY,
        )

        val source = VendorWifiTransportOperations(
            identity = identity,
            port = FakeVendorWifiMediaPort(emptyList()),
            telemetry = sink,
            telemetryContextProvider = { context },
        ) as CameraTransportTelemetrySource

        assertSame(sink, source.telemetry)
        assertSame(context, source.telemetryContextProvider())
        assertEquals(identity.sessionID.toString(), source.telemetryContextProvider().sessionID.value)
        assertEquals(identity.generation, source.telemetryContextProvider().generation)
    }

    @Test
    fun catalogQueryPreservesRuntimeOwnedIdentityAndLoadsVendorCatalogBeforeListing() = runBlocking {
        val port = FakeVendorWifiMediaPort(
            files = listOf(cameraFile(handle = 0xF0000001.toInt(), size = -1)),
        )
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val queryIdentity = queryIdentity(identity)

        val catalog = session.acquireCatalogReplacementAccess("catalog") { }
        val snapshot = try { catalog.gateway.queryCatalog(CameraCatalogQuery(queryIdentity)) }
        finally { catalog.release() }

        assertSame(queryIdentity, snapshot.identity)
        assertEquals(queryIdentity.queryID, snapshot.identity.queryID)
        assertEquals("all-media", snapshot.identity.queryFingerprint)
        assertEquals(listOf("load-catalog", "fast-initial-files"), port.calls)
        val media = snapshot.media.single()
        assertEquals(0xF0000001L, media.locator.objectHandle)
        assertEquals(0xFFFFFFFFL, media.identity.size)
        assertEquals(CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE, media.identity.strength)
        assertEquals(identity.sessionID, media.locator.sessionID)
        assertEquals(1, media.displayMetadata.orientation)
        assertEquals(6240, media.displayMetadata.imagePixelWidth)
        assertEquals(4160, media.displayMetadata.imagePixelHeight)
        assertEquals(160, media.displayMetadata.thumbnailPixelWidth)
        assertEquals(120, media.displayMetadata.thumbnailPixelHeight)

        val detailsAccess = session.acquireGalleryAccess("details")
        val details = try { detailsAccess.gateway.readObjectInfo(media) }
        finally { detailsAccess.release() }
        assertEquals(media.displayMetadata, details.displayMetadata)
        assertEquals(1L, details.storageID)
        assertEquals(100, details.displayMetadata.parentObject)
    }

    @Test
    fun originalAndCompressedDownloadsStreamThroughPortAndSessionCloseIsExactlyOnce() = runBlocking {
        val file = cameraFile(handle = 7, size = 3)
        val port = FakeVendorWifiMediaPort(files = listOf(file))
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val catalog = session.acquireCatalogReplacementAccess("catalog") { }
        val media = try {
            catalog.gateway.queryCatalog(CameraCatalogQuery(queryIdentity(identity))).media.single()
        } finally { catalog.release() }
        val originalSink = RecordingDownloadSink()
        val compressedSink = RecordingDownloadSink()

        val download = session.acquireDownloadExclusiveAccess("download") { }
        assertEquals(3L, download.gateway.writeOriginal(media, originalSink))
        assertEquals(3L, download.gateway.writeCompressed(media, compressedSink))
        download.release()
        assertEquals(byteArrayOf(1, 2, 3).toList(), originalSink.bytes().toList())
        assertEquals(byteArrayOf(1, 2, 3).toList(), compressedSink.bytes().toList())

        assertEquals(PhysicalCleanupOutcome.CLOSED, session.close("user-exit"))
        assertEquals(PhysicalCleanupOutcome.CLOSED, session.close("duplicate-exit"))
        assertEquals(
            listOf(
                "load-catalog",
                "fast-initial-files",
                "write:7:ORIGINAL",
                "write:7:COMPRESSED",
                "close:user-exit",
            ),
            port.calls,
        )
    }

    @Test
    fun largeCatalogSeedPublishesEveryOrderedPlaceholderWithoutResolvingObjectInfo() = runBlocking {
        val files = (2435 downTo 1).map { handle -> cameraFile(handle, 0) }
        val port = FakeVendorWifiMediaPort(files)
        val identity = sessionIdentity()

        val session = activeSession(identity, port)
        val catalog = session.acquireCatalogReplacementAccess("catalog") { }
        val snapshot = try {
            catalog.gateway.queryCatalog(CameraCatalogQuery(queryIdentity(identity)))
        } finally { catalog.release() }

        assertEquals(2435, snapshot.media.size)
        assertEquals((2435L downTo 1L).toList(), snapshot.media.map { it.locator.objectHandle })
        assertEquals(0, port.resolveCalls)
        assertTrue(snapshot.media.all { it.formatHints.isEmpty() })
        assertTrue(snapshot.media.all { it.identity.strength == CameraMediaIdentityStrength.SESSION_ONLY })
        assertTrue(snapshot.media.all { DownloadRecoveryPolicy.stableMediaKey(it.identity) == null })
    }

    @Test
    fun objectInfoFromAnotherStorageCannotHydrateSameHandle() = runBlocking {
        val file = cameraFile(handle = 7, size = 3)
        val port = FakeVendorWifiMediaPort(listOf(file))
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val catalog = session.acquireCatalogReplacementAccess("catalog") {}
        val media = try {
            catalog.gateway.queryCatalog(CameraCatalogQuery(queryIdentity(identity))).media.single()
        } finally { catalog.release() }
        val details = session.acquireGalleryAccess("details")
        val foreign = media.copy(locator = media.locator.copy(storageID = 2))
        try {
            assertTrue(runCatching { details.gateway.readObjectInfo(foreign) }.isFailure)
        } finally { details.release() }
    }

    @Test
    fun resolvedStorageAndFilenameCannotBeReplacedByFreshMetadataForSameHandle() = runBlocking {
        val file = cameraFile(7, 3)
        val port = FakeVendorWifiMediaPort(listOf(file))
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val catalog = session.acquireCatalogReplacementAccess("catalog") {}
        val media = try {
            catalog.gateway.queryCatalog(CameraCatalogQuery(queryIdentity(identity))).media.single()
        } finally { catalog.release() }
        val details = session.acquireGalleryAccess("details")
        val unknown = media.copy(locator = media.locator.copy(storageID = 0))
        try {
            for (candidate in listOf(
                unknown.copy(identity = media.identity.copy(storageIdentity = "2")),
                unknown.copy(identity = media.identity.copy(filename = "OTHER.JPG")),
                unknown.copy(identity = media.identity.copy(size = 9)),
            )) {
                assertTrue(runCatching { details.gateway.readObjectInfo(candidate) }.isFailure)
            }
        } finally { details.release() }
        val access = session.acquireDownloadExclusiveAccess("download") {}
        val changed = unknown.copy(identity = media.identity.copy(storageIdentity = "2"))
        val sink = RecordingDownloadSink()
        try {
            assertTrue(runCatching { access.gateway.writeOriginal(changed, sink) }.isFailure)
            assertTrue(runCatching { access.gateway.writeCompressed(changed, sink) }.isFailure)
            assertTrue(sink.bytes().isEmpty())
        } finally { access.release() }
    }

    private fun activeSession(
        identity: CameraSessionIdentity,
        port: VendorWifiMediaPort,
    ): ActiveCameraSession = VendorWifiPtpSession.create(
        identity = identity,
        capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
        port = port,
    ).activeSession

    private class FakeVendorWifiMediaPort(
        private val files: List<CameraFile>,
    ) : VendorWifiMediaPort {
        val calls = mutableListOf<String>()
        var resolveCalls = 0

        override suspend fun loadCatalog() {
            calls += "load-catalog"
        }

        override suspend fun fastInitialFiles(): List<CameraFile> {
            calls += "fast-initial-files"
            return files
        }

        override suspend fun resolveFile(handle: Int): CameraFile? {
            resolveCalls += 1
            return files.firstOrNull { it.info.handle == handle }
        }

        override suspend fun readThumbnail(handle: Int, validate: (ObjectInfo) -> Unit): ByteArray = byteArrayOf(4)

        override suspend fun readPreview(handle: Int, validate: (ObjectInfo) -> Unit): ByteArray = byteArrayOf(5)

        override suspend fun writeFile(
            handle: Int,
            mode: TransferDownloadMode,
            sink: CameraDownloadSink,
            validate: (ObjectInfo) -> Unit,
        ): Long {
            validate(files.single { it.info.handle == handle }.info)
            calls += "write:$handle:${mode.name}"
            return sink.withOutputStream { output ->
                output.write(byteArrayOf(1, 2, 3))
                3L
            }
        }

        override suspend fun drainCancelledCommand(): PhysicalCleanupOutcome =
            PhysicalCleanupOutcome.DRAINED

        override suspend fun close(reason: String): PhysicalCleanupOutcome {
            calls += "close:$reason"
            return PhysicalCleanupOutcome.CLOSED
        }
    }

    private class RecordingDownloadSink : CameraDownloadSink {
        private val output = ByteArrayOutputStream()

        override suspend fun <T> withOutputStream(
            block: suspend (OutputStream) -> T,
        ): T = block(output)

        fun bytes(): ByteArray = output.toByteArray()
    }

    private fun sessionIdentity(): CameraSessionIdentity = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-x-t5",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 1,
    )

    private fun queryIdentity(session: CameraSessionIdentity): CameraCatalogQueryIdentity =
        CameraCatalogQueryIdentity(
            cameraID = session.cameraID,
            sessionID = session.sessionID,
            queryID = UUID.randomUUID(),
            queryFingerprint = "all-media",
        )

    private fun cameraFile(handle: Int, size: Int): CameraFile = CameraFile(
        ObjectInfo(
            handle = handle,
            storageId = 1,
            format = 0x3801,
            compressedSize = size,
            thumbFormat = 0x3801,
            thumbCompressedSize = 1,
            thumbPixWidth = 160,
            thumbPixHeight = 120,
            imagePixWidth = 6240,
            imagePixHeight = 4160,
            parentObject = 100,
            filename = "DSCF0001.JPG",
            captureDate = "20260802T100000",
            orientation = 1,
        ),
    )
}
