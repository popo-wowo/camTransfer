package com.camtransfer.media

import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMediaAccessTest {

    @Test
    fun catalogReplacementUsesExclusiveCapabilityAfterGalleryChildrenJoin() = runBlocking {
        val operations = RecordingOperations()
        val session = ActiveCameraSession.create(
            identity = identity(),
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val gallery = session.acquireGalleryAccess("thumbnail")
        val catalog = session.acquireCatalogReplacementAccess("catalog-refresh") {
            gallery.release()
        }

        catalog.gateway.queryCatalog(
            CameraCatalogQuery(
                CameraCatalogIdentity(
                    cameraID = session.identity.cameraID,
                    sessionID = session.identity.sessionID,
                    catalogGeneration = 1,
                    snapshotID = UUID.randomUUID(),
                    queryFingerprint = "all",
                ),
            ),
        )

        assertEquals(listOf("catalog"), operations.calls)
        catalog.release()
    }

    @Test
    fun revokedGalleryCapabilityCannotReachPhysicalTransport() = runBlocking {
        val operations = RecordingOperations()
        val session = ActiveCameraSession.create(
            identity = identity(),
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val gallery = session.acquireGalleryAccess("thumbnail")
        val download = session.acquireDownloadExclusiveAccess("batch-1") { }

        val failure = runCatching {
            gallery.gateway.readThumbnail(media(session.identity, 9))
        }.exceptionOrNull()

        assertTrue(failure is CameraMediaAdmissionDenied)
        assertEquals(emptyList<String>(), operations.calls)
        download.release()
        gallery.release()
    }

    private class RecordingOperations : CameraTransportOperations {
        val calls = mutableListOf<String>()

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot {
            calls += "catalog"
            return CameraCatalogSnapshot(query.identity, emptyList())
        }

        override suspend fun readObjectInfo(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ) = CameraObjectDetails("DSCF0009.JPG", 9)

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray {
            calls += "thumbnail:${media.locator.objectHandle}"
            return byteArrayOf(9)
        }

        override suspend fun readPreview(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ) = byteArrayOf(9)

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ) = 9L

        override suspend fun writeCompressed(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ) = 9L

        override suspend fun drainCancelledCommand(context: CameraCommandContext) =
            PhysicalCleanupOutcome.DRAINED

        override suspend fun close(reason: String) = PhysicalCleanupOutcome.CLOSED
    }

    private fun identity() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 3,
    )

    private fun media(identity: CameraSessionIdentity, handle: Long) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = identity.cameraID,
            storageIdentity = "storage-1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 9,
            captureDate = "20260814T120000",
            filename = "DSCF0009.JPG",
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(identity.sessionID, 1, handle),
    )
}
