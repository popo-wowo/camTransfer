package com.camtransfer.viewmodel

import android.graphics.Bitmap
import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.gallery.CameraDecodedImage
import com.camtransfer.gallery.CameraGalleryHDPreviewLoadState
import com.camtransfer.gallery.CameraGalleryHDPreviewMode
import com.camtransfer.gallery.CameraGalleryHDPreviewSnapshot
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertSame
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BrowseViewModelSnapshotTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun immutablePresentationProjectsCatalogAndCachedThumbnailsWithoutCameraSession() = runTest(dispatcher) {
        val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1)
        val first = media(session, 1, "DSCF0001.JPG")
        val identity = CameraCatalogIdentity(session.cameraID, session.sessionID, 1, UUID.randomUUID())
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

    @Test
    fun rejectedViewportPublishesDeterministicError() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents(viewportAccepted = false)
        val viewModel = BrowseViewModel()
        viewModel.attach(presentation, intents)

        viewModel.loadVisibleThumbnails(listOf(1))
        advanceUntilIdle()

        assertEquals("Gallery viewport request was rejected", viewModel.error.value)
    }

    @Test
    fun rejectedHdActivationClearsLoadingAndMarksHandleFailed() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents(hdAccepted = false)
        val viewModel = BrowseViewModel()
        viewModel.attach(presentation, intents)
        val file = viewModel.files.value.single()

        viewModel.loadPreviewImage(file)
        advanceUntilIdle()

        assertFalse(file.info.handle in viewModel.loadingPreviewHandles.value)
        assertTrue(file.info.handle in viewModel.failedPreviewHandles.value)
    }

    @Test
    fun previewDismissClosesUiOnlyAfterRuntimeExitIsAccepted() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents()
        val viewModel = BrowseViewModel()
        var dismissed = false
        viewModel.attach(presentation, intents)

        viewModel.dismissPreview { dismissed = true }

        assertFalse(dismissed)
        advanceUntilIdle()
        assertEquals(1, intents.exitCalls)
        assertTrue(dismissed)
    }

    @Test
    fun rejectedPreviewDismissKeepsUiOpenAndPublishesError() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents(exitAccepted = false)
        val viewModel = BrowseViewModel()
        var dismissed = false
        viewModel.attach(presentation, intents)

        viewModel.dismissPreview { dismissed = true }
        advanceUntilIdle()

        assertEquals(1, intents.exitCalls)
        assertFalse(dismissed)
        assertEquals("Preview dismiss was rejected", viewModel.error.value)
    }

    @Test
    fun failedPreviewDismissKeepsUiOpenAndPublishesCause() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents(exitFailure = IllegalStateException("exit failed"))
        val viewModel = BrowseViewModel()
        var dismissed = false
        viewModel.attach(presentation, intents)

        viewModel.dismissPreview { dismissed = true }
        advanceUntilIdle()

        assertEquals(1, intents.exitCalls)
        assertFalse(dismissed)
        assertEquals("exit failed", viewModel.error.value)
    }

    @Test
    fun rejectedHdExitRestoresPreviousBrowseMode() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val intents = RecordingGalleryIntents(exitAccepted = false)
        val viewModel = BrowseViewModel()
        viewModel.attach(presentation, intents)
        viewModel.setBrowseMode(com.camtransfer.viewmodel.gallery.GalleryBrowseMode.HD_PREVIEW)

        viewModel.setBrowseMode(com.camtransfer.viewmodel.gallery.GalleryBrowseMode.THUMBNAIL)
        advanceUntilIdle()

        assertEquals(
            com.camtransfer.viewmodel.gallery.GalleryBrowseMode.HD_PREVIEW,
            viewModel.browseModeState.value.mode,
        )
    }

    @Test
    fun metadataRevisionKeepsExistingThumbnailAndHdCaches() = runTest(dispatcher) {
        val (presentation, media) = presentation()
        val viewModel = BrowseViewModel()
        viewModel.attach(
            presentation.copy(
                thumbnails = CameraGalleryThumbnailPipelineState(cache = mapOf(1L to byteArrayOf(9))),
            ),
            RecordingGalleryIntents(),
        )
        val revised = requireNotNull(presentation.catalog).copy(
            identity = presentation.catalog.identity.copy(snapshotID = UUID.randomUUID()),
            media = listOf(media.copy(metadataResolved = true)),
            metadataRevision = 1,
        )

        viewModel.attach(
            presentation.copy(
                catalog = revised,
                thumbnails = CameraGalleryThumbnailPipelineState(),
            ),
            RecordingGalleryIntents(),
        )

        assertEquals(listOf(9.toByte()), viewModel.thumbnailState(1).value?.toList())
    }

    @Test
    fun runtimeDecodedArtifactsArePublishedByReferenceForUiDisplay() = runTest(dispatcher) {
        val (presentation, _) = presentation()
        val identity = requireNotNull(presentation.catalog).identity
        val thumbnail = Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
        val preview = Bitmap.createBitmap(4, 5, Bitmap.Config.ARGB_8888)
        val viewModel = BrowseViewModel()

        viewModel.attach(
            presentation.copy(
                thumbnails = CameraGalleryThumbnailPipelineState(
                    decodedCache = mapOf(1L to CameraDecodedImage(thumbnail)),
                ),
                hd = CameraGalleryHDPreviewSnapshot(
                    catalogIdentity = identity,
                    entries = mapOf(
                        1L to CameraGalleryHDPreviewLoadState.Loaded(
                            bytes = byteArrayOf(9),
                            decoded = CameraDecodedImage(preview),
                            displayMetadata = com.camtransfer.media.CameraMediaDisplayMetadata(),
                        ),
                    ),
                ),
            ),
            RecordingGalleryIntents(),
        )

        assertSame(thumbnail, viewModel.runtimeDecodedThumbnails.value[1])
        assertSame(preview, viewModel.runtimeDecodedPreviews.value[1])
    }

    private class RecordingGalleryIntents(
        private val viewportAccepted: Boolean = true,
        private val hdAccepted: Boolean = true,
        private val exitAccepted: Boolean = true,
        private val exitFailure: Throwable? = null,
    ) : CameraGalleryIntentGateway {
        var viewportHandles = emptyList<Long>()
        var viewportRevision = 0L
        var exitCalls = 0

        override suspend fun submitViewport(handles: List<Long>, revision: Long): Boolean {
            viewportHandles = handles
            viewportRevision = revision
            return viewportAccepted
        }

        override suspend fun activateHd(currentHandle: Long, mode: CameraGalleryHDPreviewMode): Boolean = hdAccepted
        override suspend fun exitHd(): Boolean {
            exitCalls += 1
            exitFailure?.let { throw it }
            return exitAccepted
        }
    }

    private fun presentation(): Pair<CameraGalleryPresentation, CameraMediaReference> {
        val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1)
        val media = media(session, 1, "DSCF0001.JPG")
        val identity = CameraCatalogIdentity(session.cameraID, session.sessionID, 1, UUID.randomUUID())
        return CameraGalleryPresentation(
            catalog = CameraGallerySnapshot(identity, listOf(media)),
            thumbnails = CameraGalleryThumbnailPipelineState(),
            hd = null,
            mode = CameraGalleryMode.THUMBNAILS,
        ) to media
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
