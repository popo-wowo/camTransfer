package com.camtransfer.viewmodel

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.gallery.CameraGalleryHDPreviewMode
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryMode
import com.camtransfer.gallery.CameraGalleryPresentation
import com.camtransfer.gallery.CameraGalleryThumbnailPipelineState
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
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
    fun immutablePresentationProjectsCatalogAndCachedThumbnailsWithoutCameraSession() = runTest(dispatcher) {
        val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1)
        val first = media(session, 1, "DSCF0001.JPG")
        val identity = CameraCatalogIdentity(session.cameraID, session.sessionID, 1, UUID.randomUUID(), "all")
        val intents = RecordingGalleryIntents()
        val viewModel = BrowseViewModel()

        viewModel.attach(
            CameraGalleryPresentation(
                catalog = CameraGallerySnapshot(identity, listOf(first)),
                thumbnails = CameraGalleryThumbnailPipelineState(cache = mapOf(1L to byteArrayOf(9))),
                hd = null,
                mode = CameraGalleryMode.THUMBNAILS,
            ),
            intents,
        )
        viewModel.loadVisibleThumbnails(listOf(1))
        advanceUntilIdle()

        assertEquals(listOf(1), viewModel.files.value.map { it.info.handle })
        assertEquals(listOf(9.toByte()), viewModel.thumbnailState(1).value?.toList())
        assertEquals(listOf(1L), intents.viewportHandles)
        assertTrue(intents.viewportRevision > 0)
    }

    private class RecordingGalleryIntents : CameraGalleryIntentGateway {
        var viewportHandles = emptyList<Long>()
        var viewportRevision = 0L

        override suspend fun submitViewport(handles: List<Long>, revision: Long): Boolean {
            viewportHandles = handles
            viewportRevision = revision
            return true
        }

        override suspend fun activateHd(currentHandle: Long, mode: CameraGalleryHDPreviewMode): Boolean = true
        override suspend fun exitHd(): Boolean = true
    }

    private fun media(session: CameraSessionIdentity, handle: Long, filename: String) =
        CameraMediaReference(
            identity = CameraMediaIdentity(
                cameraID = session.cameraID,
                storageIdentity = null,
                persistentObjectUID = null,
                parentPathFingerprint = null,
                format = 0x3801,
                size = 10,
                captureDate = "20260813",
                filename = filename,
                strength = CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
            ),
            locator = CameraMediaLocator(session.sessionID, 0, handle),
            metadataResolved = true,
        )
}
