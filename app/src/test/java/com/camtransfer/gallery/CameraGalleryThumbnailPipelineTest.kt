package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaFailureDisposition
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraGalleryThumbnailPipelineTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun productionLoadDecodeAndFailurePathsEmitCorrelatedTelemetry() = runBlocking {
        val session = session()
        val fence = fence(session)
        val sink = RecordingCameraRuntimeTelemetrySink()
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 2L) throw IllegalStateException("private transport detail")
            jpeg(handle)
        }
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            classifyFailure = { CameraMediaFailureDisposition.ITEM },
            decodeRuntime = decodeRuntime { it == fence },
            telemetry = sink,
        )

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        await { 1L in pipeline.state.value.loadedHandles && 2L in pipeline.state.value.failedHandles }

        assertEquals(
            listOf(
                CameraRuntimeEvent.THUMBNAIL_ENCODED,
                CameraRuntimeEvent.THUMBNAIL_DECODED,
                CameraRuntimeEvent.THUMBNAIL_FAILED,
            ),
            sink.events.map { it.event },
        )
        assertTrue(sink.events.all { it.correlations.catalogID?.value == fence.snapshotID.toString() })
        assertTrue(sink.events.none { it.render().contains("private transport detail") })
        pipeline.cancelAndJoin()
    }

    @Test
    fun singleWorkerDropsSupersededPendingViewportAndPublishesLatestInOrder() = runBlocking {
        val session = session()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 1L) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            jpeg(handle)
        }
        val fence = fence(session)
        val pipeline = pipeline(gateway, currentFence = { it == fence })

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        firstStarted.await()
        pipeline.submitViewport(fence, listOf(media(session, 3), media(session, 4)))
        releaseFirst.complete(Unit)

        await { pipeline.state.value.loadedHandles == setOf(1L, 3L, 4L) }

        assertEquals(listOf(1L, 3L, 4L), gateway.reads)
        assertEquals(1, gateway.maxConcurrentReads)
        assertEquals(setOf(1L, 3L, 4L), pipeline.state.value.cache.keys)
        assertNull(pipeline.state.value.inFlightHandle)
        pipeline.cancelAndJoin()
    }

    @Test
    fun staleSnapshotResultIsRejectedAndNewSnapshotStartsWithCleanState() = runBlocking {
        val session = session()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var currentFence = fence(session)
        val firstFence = currentFence
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 1L) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            jpeg(handle)
        }
        val pipeline = pipeline(gateway, currentFence = { it == currentFence })

        pipeline.submitViewport(firstFence, listOf(media(session, 1)))
        firstStarted.await()
        currentFence = firstFence.copy(
            catalog = firstFence.catalog.copy(snapshotID = UUID.randomUUID()),
        )
        pipeline.submitViewport(currentFence, listOf(media(session, 2)))
        releaseFirst.complete(Unit)

        await { pipeline.state.value.loadedHandles == setOf(2L) }

        assertEquals(listOf(1L, 2L), gateway.reads)
        assertEquals(setOf(2L), pipeline.state.value.cache.keys)
        assertFalse(1L in pipeline.state.value.loadedHandles)
        pipeline.cancelAndJoin()
    }

    @Test
    fun nonTerminalFailureIsRecordedAndWorkerContinues() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 1L) throw IllegalStateException("thumbnail unavailable")
            jpeg(handle)
        }
        val failures = mutableListOf<CameraGalleryThumbnailTerminalFailure>()
        val pipeline = pipeline(gateway, currentFence = { it == fence }, failures = failures)

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        await { pipeline.state.value.loadedHandles == setOf(2L) }

        assertEquals(setOf(1L), pipeline.state.value.failedHandles)
        assertEquals(emptyList<CameraGalleryThumbnailTerminalFailure>(), failures)
        assertNull(pipeline.state.value.terminalFailure)
        pipeline.cancelAndJoin()
    }

    @Test
    fun retryableFailureCanBeResubmittedWithoutMessageMatching() = runBlocking {
        val session = session()
        val fence = fence(session)
        var attempts = 0
        val gateway = RecordingGateway(session) { handle ->
            attempts += 1
            if (attempts == 1) error("opaque content failure")
            jpeg(handle)
        }
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            classifyFailure = { CameraMediaFailureDisposition.RETRYABLE },
            decodeRuntime = decodeRuntime { it == fence },
        )

        pipeline.submitViewport(fence, listOf(media(session, 1)))
        await { 1L in pipeline.state.value.retryableHandles }
        pipeline.submitViewport(fence, listOf(media(session, 1)))
        await { pipeline.state.value.loadedHandles == setOf(1L) }

        assertEquals(2, attempts)
        assertTrue(pipeline.state.value.retryableHandles.isEmpty())
        pipeline.cancelAndJoin()
    }

    @Test
    fun scrollingPastSixtySmallThumbnailsKeepsEarlierArtifactAndAvoidsCameraReread() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = pipeline(gateway, currentFence = { it == fence })

        pipeline.submitViewport(fence, (1L..61L).map { media(session, it) })
        await { 61L in pipeline.state.value.loadedHandles }

        // The captured device reread its first thumbnail after just 61 other
        // reads, despite the encoded payloads fitting comfortably in memory.
        assertTrue(1L in pipeline.state.value.decodedCache)
        pipeline.submitViewport(fence, listOf(media(session, 1)))
        await { pipeline.state.value.inFlightHandle == null }

        assertEquals((1L..61L).toList(), gateway.reads)
        pipeline.cancelAndJoin()
    }

    @Test
    fun encodedBudgetEvictionPreservesSmallDecodedArtifacts() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { handle ->
            ByteArray(1024 * 1024).also { payload ->
                payload[0] = 0xFF.toByte()
                payload[1] = 0xD8.toByte()
                payload[2] = handle.toByte()
                payload[payload.lastIndex - 1] = 0xFF.toByte()
                payload[payload.lastIndex] = 0xD9.toByte()
            }
        }
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { _, _ -> CameraDecodedImage(ByteArray(4)) },
                isCurrentCatalog = { true },
            ),
        )

        pipeline.submitViewport(fence, (1L..40L).map { media(session, it) })
        await { 40L in pipeline.state.value.loadedHandles }

        assertTrue(pipeline.state.value.cache.values.sumOf { it.size.toLong() } <= 32L * 1024 * 1024)
        assertEquals((1L..40L).toSet(), pipeline.state.value.decodedCache.keys)
        pipeline.cancelAndJoin()
    }

    @Test
    fun decodedBudgetEvictionRetainsEncodedBytesForReturnWithoutCameraReread() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { _, _ -> CameraDecodedImage(ByteArray(1024 * 1024)) },
                isCurrentCatalog = { true },
            ),
        )

        pipeline.submitViewport(fence, (1L..40L).map { media(session, it) })
        await { 40L in pipeline.state.value.loadedHandles }

        assertTrue(pipeline.state.value.decodedCache.size <= 32)
        assertEquals((1L..40L).toSet(), pipeline.state.value.cache.keys)
        pipeline.submitViewport(fence, listOf(media(session, 1)))
        await { 1L in pipeline.state.value.loadedHandles }
        assertEquals((1L..40L).toList(), gateway.reads)
        pipeline.cancelAndJoin()
    }

    @Test
    fun loadedThumbnailCachesUseBoundedLru() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            decodeRuntime = decodeRuntime { it == fence },
            maxCacheEntries = 2,
        )

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        await { pipeline.state.value.loadedHandles.size == 2 }
        pipeline.submitViewport(fence, listOf(media(session, 1)))
        pipeline.submitViewport(fence, listOf(media(session, 3)))
        await { 3L in pipeline.state.value.loadedHandles }

        assertEquals(setOf(1L, 3L), pipeline.state.value.cache.keys)
        pipeline.cancelAndJoin()
    }

    @Test
    fun metadataChangeRetransformsCachedBytesWithoutReadingCameraAgain() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        var transforms = 0
        val pipeline = CameraGalleryThumbnailPipeline(
            gateway = gateway,
            scope = scope,
            isFenceCurrent = { it == fence },
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
                displayTransformer = { decoded, _, _, _ ->
                    transforms += 1
                    decoded
                },
            ),
        )

        pipeline.submitViewport(fence, listOf(media(session, 1, orientation = 1)))
        await { transforms == 1 }
        pipeline.submitViewport(fence, listOf(media(session, 1, orientation = 2)))
        await { pipeline.state.value.decodedMetadata[1L]?.orientation == 2 }

        assertEquals(2, transforms)
        assertEquals(listOf(1L), gateway.reads)
        pipeline.cancelAndJoin()
    }

    @Test
    fun suspendAndJoinCancelsInflightReadSilentlyAndAllowsLaterResume() = runBlocking {
        val session = session()
        val fence = fence(session)
        val firstStarted = CompletableDeferred<Unit>()
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 1L) {
                firstStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            jpeg(handle)
        }
        val failures = mutableListOf<CameraGalleryThumbnailTerminalFailure>()
        val pipeline = pipeline(gateway, currentFence = { it == fence }, failures = failures)

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        firstStarted.await()
        pipeline.suspendAndJoin()

        assertTrue(pipeline.state.value.isSuspended)
        assertNull(pipeline.state.value.inFlightHandle)
        assertTrue(failures.isEmpty())

        pipeline.resume()
        pipeline.submitViewport(fence, listOf(media(session, 2)))
        await { pipeline.state.value.loadedHandles == setOf(2L) }
        pipeline.cancelAndJoin()
    }

    @Test
    fun terminalFailureStopsPendingWorkAndCallsOwnerExactlyOnce() = runBlocking {
        val session = session()
        val fence = fence(session)
        val terminal = TerminalTransportException()
        val gateway = RecordingGateway(session) { handle ->
            if (handle == 1L) throw terminal
            jpeg(handle)
        }
        val failures = mutableListOf<CameraGalleryThumbnailTerminalFailure>()
        val pipeline = pipeline(
            gateway = gateway,
            currentFence = { it == fence },
            failures = failures,
            isTerminal = { it is TerminalTransportException },
        )

        pipeline.submitViewport(fence, listOf(media(session, 1), media(session, 2)))
        await { failures.size == 1 }

        assertEquals(listOf(1L), gateway.reads)
        assertEquals(1L, failures.single().objectHandle)
        assertTrue(pipeline.state.value.terminalFailure?.cause === terminal)
        pipeline.submitViewport(fence, listOf(media(session, 3)))
        delay(30)
        assertEquals(listOf(1L), gateway.reads)
        pipeline.cancelAndJoin()
    }

    @Test
    fun cancelAndJoinIsTerminalAndRejectsLaterSubmissions() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = pipeline(gateway, currentFence = { it == fence })

        pipeline.cancelAndJoin()
        pipeline.submitViewport(fence, listOf(media(session, 1)))
        delay(30)

        assertTrue(pipeline.state.value.isCancelled)
        assertEquals(emptyList<Long>(), gateway.reads)
    }

    @Test
    fun submissionRejectsMediaFromAnotherSessionBeforeStartingWorker() = runBlocking {
        val session = session()
        val fence = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = pipeline(gateway, currentFence = { it == fence })
        val staleMedia = media(
            session.copy(sessionID = UUID.randomUUID()),
            handle = 1,
        )

        val failure = runCatching {
            pipeline.submitViewport(fence, listOf(staleMedia))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals(emptyList<Long>(), gateway.reads)
        pipeline.cancelAndJoin()
    }

    @Test
    fun sameHandleOnReplacementSnapshotCannotReuseLoadedBytes() = runBlocking {
        val session = session()
        var current = fence(session)
        val gateway = RecordingGateway(session) { jpeg(it) }
        val pipeline = pipeline(gateway, currentFence = { it == current })
        val first = media(session, 1)
        pipeline.submitViewport(current, listOf(first))
        await { 1L in pipeline.state.value.loadedHandles }
        current = current.copy(catalog = current.catalog.copy(snapshotID = UUID.randomUUID()))
        pipeline.submitViewport(current, listOf(first.copy(locator = first.locator.copy(storageID = 2))))
        await { pipeline.state.value.inFlightHandle == null && 1L in pipeline.state.value.loadedHandles }
        assertEquals(listOf(1L, 1L), gateway.reads)
        pipeline.cancelAndJoin()
    }

    private fun pipeline(
        gateway: GalleryMediaGateway,
        currentFence: (CameraGalleryThumbnailFence) -> Boolean,
        failures: MutableList<CameraGalleryThumbnailTerminalFailure> = mutableListOf(),
        isTerminal: (Throwable) -> Boolean = { false },
    ) = CameraGalleryThumbnailPipeline(
        gateway = gateway,
        scope = scope,
        isFenceCurrent = currentFence,
        classifyFailure = { error ->
            if (isTerminal(error)) CameraMediaFailureDisposition.TERMINAL
            else CameraMediaFailureDisposition.ITEM
        },
        onTerminalFailure = { failures += it },
        decodeRuntime = decodeRuntime(currentFence),
    )

    private fun decodeRuntime(currentFence: (CameraGalleryThumbnailFence) -> Boolean) =
        CameraGalleryDecodeRuntime(
            decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
            isCurrentCatalog = { catalog ->
                currentFence(
                    CameraGalleryThumbnailFence(
                        session = sessionFor(catalog),
                        catalog = catalog,
                    ),
                )
            },
        )

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(2_000) {
            while (!condition()) delay(1)
        }
    }

    private class RecordingGateway(
        override val identity: CameraSessionIdentity,
        private val read: suspend (Long) -> ByteArray,
    ) : GalleryMediaGateway {
        private val lock = Any()
        private var activeReads = 0
        private var mutableMaxConcurrentReads = 0
        private val mutableReads = mutableListOf<Long>()

        val reads: List<Long> get() = synchronized(lock) { mutableReads.toList() }
        val maxConcurrentReads: Int get() = synchronized(lock) { mutableMaxConcurrentReads }

        override suspend fun readThumbnail(media: CameraMediaReference): ByteArray {
            val handle = media.locator.objectHandle
            synchronized(lock) {
                mutableReads += handle
                activeReads += 1
                mutableMaxConcurrentReads = maxOf(mutableMaxConcurrentReads, activeReads)
            }
            return try {
                read(handle)
            } finally {
                synchronized(lock) { activeReads -= 1 }
            }
        }

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails = error("unused")
        override suspend fun readPreview(media: CameraMediaReference): ByteArray = error("unused")
    }

    private class TerminalTransportException : IllegalStateException("transport lost")

    private fun session() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 3,
    )

    private fun sessionFor(catalog: CameraCatalogIdentity) = CameraSessionIdentity(
        sessionID = catalog.sessionID,
        cameraID = catalog.cameraID,
        transport = CameraTransportKind.WIFI_PTP,
        generation = 3,
    )

    private fun fence(session: CameraSessionIdentity) = CameraGalleryThumbnailFence(
        session = session,
        catalog = CameraCatalogIdentity(
            cameraID = session.cameraID,
            sessionID = session.sessionID,
            catalogGeneration = 7,
            snapshotID = UUID.randomUUID(),
        ),
    )

    private fun media(
        session: CameraSessionIdentity,
        handle: Long,
        orientation: Int? = null,
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = session.cameraID,
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = null,
            format = 0x3801,
            size = handle,
            captureDate = "20260814",
            filename = "DSCF$handle.JPG",
            strength = CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
        ),
        locator = CameraMediaLocator(session.sessionID, 1, handle),
        displayMetadata = CameraMediaDisplayMetadata(orientation = orientation),
    )

    private companion object {
        fun jpeg(value: Long) = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), value.toByte(), 0xFF.toByte(), 0xD9.toByte(),
        )
    }
}
