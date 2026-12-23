package com.camtransfer.gallery

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class CameraGallerySessionTest {

    @Test
    fun thumbnailAndHighDefinitionCachesAreIndependentAndModeGated() = runBlocking {
        val fixture = fixture()

        fixture.gallery.submitThumbnailViewport(listOf(fixture.media))
        eventually { fixture.gallery.thumbnailPipelineState.value.loadedHandles == setOf(1L) }
        fixture.gallery.suspendAndJoinAll()
        fixture.gallery.activateOnlyHighDefinition(
            CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, fixture.media),
        )
        eventually {
            fixture.gallery.hdPreviewPipelineState.value.entries[1L] is CameraGalleryHDPreviewLoadState.Loaded
        }

        assertArrayEquals(jpeg(1), fixture.gallery.thumbnailPipelineState.value.cache[1L])
        val loaded = fixture.gallery.hdPreviewPipelineState.value.entries[1L] as CameraGalleryHDPreviewLoadState.Loaded
        assertArrayEquals(jpeg(2), loaded.bytes)
        assertEquals(listOf("thumbnail:1", "preview:1"), fixture.gateway.calls)
    }

    @Test
    fun staleCatalogIdentityCannotPublishLateThumbnail() = runBlocking {
        val fixture = fixture()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.gateway.thumbnailBlock = {
            started.complete(Unit)
            release.await()
            jpeg(9)
        }
        fixture.gallery.submitThumbnailViewport(listOf(fixture.media))
        started.await()
        fixture.currentCatalog = fixture.snapshot.identity.copy(snapshotID = UUID.randomUUID())
        release.complete(Unit)
        eventually { fixture.gallery.thumbnailPipelineState.value.inFlightHandle == null }

        assertFalse(1L in fixture.gallery.thumbnailPipelineState.value.loadedHandles)
        assertNull(fixture.gallery.thumbnailPipelineState.value.cache[1L])
    }

    @Test
    fun exitRequestsRuntimeDisconnectWithoutClosingGateway() = runBlocking {
        val fixture = fixture()
        var disconnectReason: String? = null
        val gallery = CameraGallerySession(
            snapshot = fixture.snapshot,
            gateway = fixture.gateway,
            isCurrentCatalog = { true },
            requestDisconnect = { disconnectReason = it },
        )

        gallery.exit("gallery-exit")

        assertEquals("gallery-exit", disconnectReason)
        assertEquals(0, fixture.gateway.closeCalls)
    }

    @Test
    fun immutableCatalogReplacementUpdatesMembershipWithoutChangingGenerationFence() = runBlocking {
        val fixture = fixture()
        val added = media(fixture.gateway.identity).copy(
            locator = CameraMediaLocator(fixture.gateway.identity.sessionID, 1, 2),
        )
        val replacement = fixture.snapshot.copy(
            identity = fixture.snapshot.identity.copy(snapshotID = UUID.randomUUID()),
            media = listOf(fixture.media, added),
            metadataRevision = 1,
        )

        fixture.gallery.publishSnapshot(replacement)
        fixture.currentCatalog = replacement.identity

        assertEquals(listOf(1L, 2L), fixture.gallery.currentSnapshot.value.media.map { it.locator.objectHandle })
        fixture.gallery.submitThumbnailViewport(listOf(added))
        eventually { 2L in fixture.gallery.thumbnailPipelineState.value.loadedHandles }
        fixture.currentCatalog = fixture.snapshot.identity.copy(catalogGeneration = 2)
        fixture.gallery.submitThumbnailViewport(listOf(fixture.media))
        eventually { fixture.gallery.thumbnailPipelineState.value.inFlightHandle == null }
        assertFalse(1L in fixture.gallery.thumbnailPipelineState.value.loadedHandles)
    }

    @Test
    fun newerMetadataRevisionReplacesCurrentButOldRevisionCannotRollBack() {
        val fixture = fixture()
        val newer = fixture.snapshot.copy(
            identity = fixture.snapshot.identity.copy(snapshotID = UUID.randomUUID()),
            resolvedMetadataCount = 1,
            metadataRevision = 1,
        )

        assertTrue(fixture.gallery.publishSnapshot(newer))
        assertFalse(fixture.gallery.publishSnapshot(fixture.snapshot))
        assertEquals(newer.identity.snapshotID, fixture.gallery.currentSnapshot.value.identity.snapshotID)
    }

    @Test
    fun metadataRevisionKeepsThumbnailCacheWithinCatalogGeneration() = runBlocking {
        val fixture = fixture()
        fixture.gallery.submitThumbnailViewport(listOf(fixture.media))
        eventually { fixture.gallery.thumbnailPipelineState.value.loadedHandles == setOf(1L) }
        val newer = fixture.snapshot.copy(
            identity = fixture.snapshot.identity.copy(snapshotID = UUID.randomUUID()),
            resolvedMetadataCount = 1,
            metadataRevision = 1,
        )

        assertTrue(fixture.gallery.publishSnapshot(newer))
        fixture.currentCatalog = newer.identity
        fixture.gallery.submitThumbnailViewport(listOf(fixture.media))
        eventually { fixture.gallery.thumbnailPipelineState.value.inFlightHandle == null }

        assertEquals(setOf(1L), fixture.gallery.thumbnailPipelineState.value.cache.keys)
        assertEquals(listOf("thumbnail:1"), fixture.gateway.calls)
    }

    @Test
    fun metadataRevisionAutomaticallyRetransformsLatestViewportWithoutCameraReread() = runBlocking {
        val session = CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = CameraTransportKind.WIFI_PTP,
            generation = 1,
        )
        val initialMedia = media(session).copy(
            displayMetadata = CameraMediaDisplayMetadata(orientation = 1),
        )
        val initial = CameraGallerySnapshot(
            identity = CameraCatalogIdentity(
                cameraID = session.cameraID,
                sessionID = session.sessionID,
                catalogGeneration = 1,
                snapshotID = UUID.randomUUID(),
            ),
            media = listOf(initialMedia),
        )
        val gateway = FakeGalleryGateway(session)
        val transforms = AtomicInteger()
        val gallery = CameraGallerySession(
            snapshot = initial,
            gateway = gateway,
            isCurrentCatalog = { it == initial.identity },
            requestDisconnect = {},
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
                displayTransformer = { decoded, _, _, _ ->
                    transforms.incrementAndGet()
                    decoded
                },
            ),
        )
        gallery.submitThumbnailViewport(listOf(initialMedia))
        eventually { gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation == 1 }
        val replacementMedia = initialMedia.copy(
            displayMetadata = CameraMediaDisplayMetadata(orientation = 2),
        )
        val replacement = initial.copy(
            media = listOf(replacementMedia),
            metadataRevision = 1,
        )

        assertTrue(gallery.publishSnapshot(replacement))
        eventually { gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation == 2 }

        assertEquals(2, transforms.get())
        assertEquals(listOf("thumbnail:1"), gateway.calls)
        gallery.cancelMediaPipelines()
    }

    @Test
    fun queuedMetadataResubmitCannotOvertakeNewerViewport() = runBlocking {
        val fixture = metadataRaceFixture()
        fixture.gallery.submitThumbnailViewport(listOf(fixture.initialMedia.first()))
        fixture.dispatcher.runAll()
        assertEquals(1, fixture.gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation)
        val revisionOneMedia = fixture.initialMedia.map { media ->
            media.copy(displayMetadata = CameraMediaDisplayMetadata(orientation = 2))
        }
        val revisionOne = fixture.snapshot.copy(media = revisionOneMedia, metadataRevision = 1)

        assertTrue(fixture.gallery.publishSnapshot(revisionOne))
        fixture.gallery.submitThumbnailViewport(listOf(revisionOneMedia.last()))
        fixture.dispatcher.runNewestUntilOnly(1)
        assertEquals(2, fixture.gallery.thumbnailPipelineState.value.decodedMetadata[2L]?.orientation)

        fixture.dispatcher.runAll()

        assertEquals(1, fixture.gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation)
        fixture.gallery.cancelMediaPipelines()
        fixture.scope.cancel()
    }

    @Test
    fun olderMetadataResubmitCannotOvertakeNewerSnapshot() = runBlocking {
        val fixture = metadataRaceFixture()
        fixture.gallery.submitThumbnailViewport(listOf(fixture.initialMedia.first()))
        fixture.dispatcher.runAll()
        val revisionOne = fixture.snapshot.copy(
            media = fixture.initialMedia.map { media ->
                media.copy(displayMetadata = CameraMediaDisplayMetadata(orientation = 2))
            },
            metadataRevision = 1,
        )
        val revisionTwo = revisionOne.copy(
            media = revisionOne.media.map { media ->
                media.copy(displayMetadata = CameraMediaDisplayMetadata(orientation = 3))
            },
            metadataRevision = 2,
        )

        assertTrue(fixture.gallery.publishSnapshot(revisionOne))
        assertTrue(fixture.gallery.publishSnapshot(revisionTwo))
        fixture.dispatcher.runNewestUntilOnly(1)
        assertEquals(3, fixture.gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation)

        fixture.dispatcher.runAll()

        assertEquals(3, fixture.gallery.thumbnailPipelineState.value.decodedMetadata[1L]?.orientation)
        fixture.gallery.cancelMediaPipelines()
        fixture.scope.cancel()
    }

    private suspend fun eventually(condition: () -> Boolean) {
        kotlinx.coroutines.withTimeout(2_000) {
            while (!condition()) kotlinx.coroutines.delay(1)
        }
    }

    private fun fixture(): Fixture {
        val session = CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = CameraTransportKind.WIFI_PTP,
            generation = 1,
        )
        val media = media(session)
        val snapshot = CameraGallerySnapshot(
            identity = CameraCatalogIdentity(
                cameraID = session.cameraID,
                sessionID = session.sessionID,
                catalogGeneration = 1,
                snapshotID = UUID.randomUUID(),
            ),
            media = listOf(media),
        )
        val gateway = FakeGalleryGateway(session)
        lateinit var fixture: Fixture
        val gallery = CameraGallerySession(
            snapshot = snapshot,
            gateway = gateway,
            isCurrentCatalog = { it == fixture.currentCatalog },
            requestDisconnect = {},
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
            ),
        )
        fixture = Fixture(snapshot, media, gateway, gallery, snapshot.identity)
        return fixture
    }

    private fun metadataRaceFixture(): MetadataRaceFixture {
        val session = CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = CameraTransportKind.WIFI_PTP,
            generation = 1,
        )
        val initialMedia = listOf(
            media(session).copy(displayMetadata = CameraMediaDisplayMetadata(orientation = 1)),
            media(session).copy(
                identity = media(session).identity.copy(filename = "DSCF0002.JPG"),
                locator = CameraMediaLocator(session.sessionID, 1, 2),
                displayMetadata = CameraMediaDisplayMetadata(orientation = 1),
            ),
        )
        val snapshot = CameraGallerySnapshot(
            identity = CameraCatalogIdentity(
                cameraID = session.cameraID,
                sessionID = session.sessionID,
                catalogGeneration = 1,
                snapshotID = UUID.randomUUID(),
            ),
            media = initialMedia,
        )
        val dispatcher = ControllableDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val gallery = CameraGallerySession(
            snapshot = snapshot,
            gateway = FakeGalleryGateway(session),
            isCurrentCatalog = { true },
            requestDisconnect = {},
            scope = scope,
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
                scope = scope,
                dispatcher = dispatcher,
            ),
        )
        return MetadataRaceFixture(snapshot, initialMedia, gallery, dispatcher, scope)
    }

    private data class Fixture(
        val snapshot: CameraGallerySnapshot,
        val media: CameraMediaReference,
        val gateway: FakeGalleryGateway,
        val gallery: CameraGallerySession,
        var currentCatalog: CameraCatalogIdentity,
    )

    private data class MetadataRaceFixture(
        val snapshot: CameraGallerySnapshot,
        val initialMedia: List<CameraMediaReference>,
        val gallery: CameraGallerySession,
        val dispatcher: ControllableDispatcher,
        val scope: CoroutineScope,
    )

    private class ControllableDispatcher : CoroutineDispatcher() {
        private val tasks = java.util.ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runNewestUntilOnly(remaining: Int) {
            var steps = 0
            while (tasks.size > remaining) {
                check(++steps < 1_000) { "dispatcher did not quiesce" }
                tasks.removeLast().run()
            }
        }

        fun runAll() {
            var steps = 0
            while (tasks.isNotEmpty()) {
                check(++steps < 1_000) { "dispatcher did not quiesce" }
                tasks.removeFirst().run()
            }
        }
    }

    private class FakeGalleryGateway(
        override val identity: CameraSessionIdentity,
    ) : GalleryMediaGateway {
        val calls = mutableListOf<String>()
        var closeCalls = 0
        var thumbnailBlock: suspend () -> ByteArray = { jpeg(1) }

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails =
            CameraObjectDetails(media.identity.filename, media.identity.size)

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            calls += "thumbnail:${media.locator.objectHandle}"
            return thumbnailBlock()
        }

        override suspend fun readPreview(media: CameraMediaReference): ByteArray {
            calls += "preview:${media.locator.objectHandle}"
            return jpeg(2)
        }
    }

    private fun media(session: CameraSessionIdentity) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = session.cameraID,
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 10,
            captureDate = "20260802T100000",
            filename = "DSCF0001.JPG",
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(session.sessionID, 1, 1),
    )

    private companion object {
        fun jpeg(value: Int) = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), value.toByte(), 0xFF.toByte(), 0xD9.toByte(),
        )
    }
}
