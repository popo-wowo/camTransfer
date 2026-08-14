package com.camtransfer.viewmodel

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowseViewModelSnapshotTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun attachObservesImmutableSnapshotReplacementsWithoutOwningCameraIo() = runTest(dispatcher) {
        val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1)
        val first = media(session, 1, "0x00000001", resolved = false)
        val identity = CameraCatalogIdentity(session.cameraID, session.sessionID, 1, UUID.randomUUID(), "all")
        val gateway = NoIoGalleryGateway(session)
        val gallery = CameraGallerySession(
            snapshot = CameraGallerySnapshot(identity, listOf(first)),
            gateway = gateway,
            isCurrentCatalog = { it == identity },
            requestDisconnect = {},
        )
        val viewModel = BrowseViewModel()
        viewModel.attach(gallery)
        advanceUntilIdle()

        val resolved = media(session, 1, "DSCF0001.JPG", resolved = true)
        val second = media(session, 2, "0x00000002", resolved = false)
        gallery.publishSnapshot(
            CameraGallerySnapshot(
                identity = identity.copy(snapshotID = UUID.randomUUID()),
                media = listOf(resolved, second),
                resolvedMetadataCount = 1,
                snapshotRevision = 1,
            ),
        )
        advanceUntilIdle()

        assertEquals(listOf(1, 2), viewModel.files.value.map { it.info.handle })
        assertEquals("DSCF0001.JPG", viewModel.files.value.first().info.filename)
        assertEquals(0, gateway.ioCalls)
        viewModel.attach(null)
    }

    @Test
    fun repeatedVisibleThumbnailRequestsShareOneInFlightCameraRead() = runTest(dispatcher) {
        val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1)
        val media = media(session, 1, "DSCF0001.JPG", resolved = true)
        val identity = CameraCatalogIdentity(session.cameraID, session.sessionID, 1, UUID.randomUUID(), "all")
        val gateway = BlockingThumbnailGateway(session)
        val gallery = CameraGallerySession(
            snapshot = CameraGallerySnapshot(identity, listOf(media)),
            gateway = gateway,
            isCurrentCatalog = { it == identity },
            requestDisconnect = {},
        )
        val viewModel = BrowseViewModel()
        viewModel.attach(gallery)
        viewModel.loadVisibleThumbnails(listOf(1))
        gateway.started.await()
        viewModel.loadVisibleThumbnails(listOf(1))
        advanceUntilIdle()

        assertEquals(1, gateway.thumbnailCalls)
        assertTrue(viewModel.thumbnailState(1).value == null)

        gateway.release.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, gateway.thumbnailCalls)
        assertEquals(listOf(9.toByte()), viewModel.thumbnailState(1).value?.toList())
        viewModel.attach(null)
    }

    private class NoIoGalleryGateway(override val identity: CameraSessionIdentity) : GalleryMediaGateway {
        var ioCalls = 0
        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails { ioCalls++; error("unexpected") }
        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray { ioCalls++; error("unexpected") }
        override suspend fun readPreview(media: CameraMediaReference): ByteArray { ioCalls++; error("unexpected") }
    }

    private class BlockingThumbnailGateway(
        override val identity: CameraSessionIdentity,
    ) : GalleryMediaGateway {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var thumbnailCalls = 0

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails =
            error("unexpected")

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            thumbnailCalls += 1
            started.complete(Unit)
            release.await()
            return byteArrayOf(9)
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray =
            error("unexpected")
    }

    private fun media(session: CameraSessionIdentity, handle: Long, filename: String, resolved: Boolean) =
        CameraMediaReference(
            identity = CameraMediaIdentity(
                cameraID = session.cameraID,
                storageIdentity = null,
                persistentObjectUID = null,
                parentPathFingerprint = null,
                format = if (resolved) 0x3801 else 0x3000,
                size = if (resolved) 10 else 0,
                captureDate = "20260813",
                filename = filename,
                strength = if (resolved) CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE else CameraMediaIdentityStrength.SESSION_ONLY,
            ),
            locator = CameraMediaLocator(session.sessionID, 0, handle),
            metadataResolved = resolved,
        )
}
