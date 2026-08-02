package com.camtransfer.media.wifi

import com.camtransfer.media.ActiveCameraSession
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.model.CameraFile
import com.camtransfer.model.ObjectInfo
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VendorWifiTransportOperationsTest {

    @Test
    fun catalogQueryPreservesRuntimeOwnedIdentityAndLoadsVendorCatalogBeforeListing() = runBlocking {
        val port = FakeVendorWifiMediaPort(
            files = listOf(cameraFile(handle = 0xF0000001.toInt(), size = -1)),
        )
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val catalogIdentity = catalogIdentity(identity)

        val snapshot = session.catalogGateway.queryCatalog(CameraCatalogQuery(catalogIdentity))

        assertSame(catalogIdentity, snapshot.identity)
        assertEquals(listOf("load-catalog", "list-files"), port.calls)
        val media = snapshot.media.single()
        assertEquals(0xF0000001L, media.locator.objectHandle)
        assertEquals(0xFFFFFFFFL, media.identity.size)
        assertEquals(CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE, media.identity.strength)
        assertEquals(identity.sessionID, media.locator.sessionID)
    }

    @Test
    fun originalAndCompressedDownloadsStreamThroughPortAndSessionCloseIsExactlyOnce() = runBlocking {
        val file = cameraFile(handle = 7, size = 3)
        val port = FakeVendorWifiMediaPort(files = listOf(file))
        val identity = sessionIdentity()
        val session = activeSession(identity, port)
        val media = session.catalogGateway
            .queryCatalog(CameraCatalogQuery(catalogIdentity(identity)))
            .media
            .single()
        val originalSink = RecordingDownloadSink()
        val compressedSink = RecordingDownloadSink()

        assertEquals(3L, session.downloadGateway.writeOriginal(media, originalSink))
        assertEquals(3L, session.downloadGateway.writeCompressed(media, compressedSink))
        assertEquals(byteArrayOf(1, 2, 3).toList(), originalSink.bytes().toList())
        assertEquals(byteArrayOf(1, 2, 3).toList(), compressedSink.bytes().toList())

        assertEquals(PhysicalCleanupOutcome.CLOSED, session.close("user-exit"))
        assertEquals(PhysicalCleanupOutcome.CLOSED, session.close("duplicate-exit"))
        assertEquals(
            listOf(
                "load-catalog",
                "list-files",
                "write:7:ORIGINAL",
                "write:7:COMPRESSED",
                "close:user-exit",
            ),
            port.calls,
        )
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

        override suspend fun loadCatalog() {
            calls += "load-catalog"
        }

        override suspend fun listFiles(): List<CameraFile> {
            calls += "list-files"
            return files
        }

        override suspend fun resolveFile(handle: Int): CameraFile? =
            files.firstOrNull { it.info.handle == handle }

        override suspend fun readThumbnail(handle: Int): ByteArray = byteArrayOf(4)

        override suspend fun readPreview(handle: Int): ByteArray = byteArrayOf(5)

        override suspend fun writeFile(
            handle: Int,
            mode: TransferDownloadMode,
            sink: CameraDownloadSink,
        ): Long {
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

    private fun catalogIdentity(session: CameraSessionIdentity): CameraCatalogIdentity =
        CameraCatalogIdentity(
            cameraID = session.cameraID,
            sessionID = session.sessionID,
            catalogGeneration = 1,
            snapshotID = UUID.randomUUID(),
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
