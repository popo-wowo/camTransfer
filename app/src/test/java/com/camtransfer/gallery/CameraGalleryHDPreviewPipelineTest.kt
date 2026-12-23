package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraGalleryHDPreviewPipelineTest {

    @Test
    fun productionLoadDecodeAndFailurePathsEmitCorrelatedTelemetry() = runBlocking {
        val identity = catalogIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
            generation = 7,
            executionState = CameraRuntimeExecutionState.GALLERY_READY,
        )
        val pipeline = CameraGalleryHDPreviewPipeline(
            catalogIdentity = identity,
            loader = { media ->
                if (media.locator.objectHandle == 2L) throw IllegalStateException("private preview detail")
                jpeg(media.locator.objectHandle)
            },
            isCurrentCatalog = { true },
            classifyFailure = { CameraGalleryHDPreviewFailureDisposition.ITEM },
            onTerminalFailure = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
            ),
            telemetry = sink,
            telemetryContext = context,
        )

        pipeline.activate(
            CameraGalleryHDPreviewFocus(
                mode = CameraGalleryHDPreviewMode.FULLSCREEN,
                current = media(identity, 1),
                next = media(identity, 2),
            ),
        )
        awaitState(pipeline, 1) { it is CameraGalleryHDPreviewLoadState.Loaded }
        awaitState(pipeline, 2) { it is CameraGalleryHDPreviewLoadState.Failed }

        assertEquals(
            listOf(
                CameraRuntimeEvent.HD_PREVIEW_ENCODED,
                CameraRuntimeEvent.HD_PREVIEW_DECODED,
                CameraRuntimeEvent.HD_PREVIEW_FAILED,
            ),
            sink.events.map { it.event },
        )
        assertTrue(sink.events.all { it.context == context })
        assertTrue(sink.events.all { it.correlations.catalogID?.value == identity.snapshotID.toString() })
        assertTrue(sink.events.none { it.render().contains("private preview detail") })
        pipeline.cancelAndJoin()
    }

    @Test
    fun fullscreenPriorityUsesCatalogOrder() {
        val identity = catalogIdentity()
        val catalog = (1L..4L).map { media(identity, it) }

        val focus = CameraGalleryHDPreviewFocusPolicy.fullscreen(catalog, currentHandle = 3L)

        assertEquals(listOf(3L, 4L, 2L), focus?.priority()?.map { it.locator.objectHandle })
    }

    @Test
    fun listAndFullscreenFocusLoadsCurrentThenNextAndPrevious() = runBlocking {
        val identity = catalogIdentity()
        val calls = mutableListOf<Long>()
        val pipeline = pipeline(identity) { media ->
            calls += media.locator.objectHandle
            jpeg(media.locator.objectHandle)
        }

        pipeline.activate(
            CameraGalleryHDPreviewFocus(
                mode = CameraGalleryHDPreviewMode.LIST,
                current = media(identity, 1),
                next = media(identity, 2),
                previous = media(identity, 3),
            ),
        )
        awaitLoaded(pipeline, 1)
        assertEquals(listOf(1L), calls)

        pipeline.activate(
            CameraGalleryHDPreviewFocus(
                mode = CameraGalleryHDPreviewMode.FULLSCREEN,
                current = media(identity, 1),
                next = media(identity, 2),
                previous = media(identity, 3),
            ),
        )
        awaitLoaded(pipeline, 3)

        assertEquals(listOf(1L, 2L, 3L), calls)
        val loaded = pipeline.state.value.entries[1L] as CameraGalleryHDPreviewLoadState.Loaded
        assertArrayEquals(jpeg(1), loaded.bytes)
        assertArrayEquals(jpeg(1), loaded.decoded.value as ByteArray)
        assertEquals(CameraGalleryHDPreviewMode.FULLSCREEN, pipeline.state.value.focus?.mode)
        pipeline.cancelAndJoin()
    }

    @Test
    fun repeatedActivationOfSameFocusIsSingleFlight() = runBlocking {
        val identity = catalogIdentity()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val pipeline = pipeline(identity) {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            jpeg(9)
        }
        val focus = CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 7))

        pipeline.activate(focus)
        started.await()
        pipeline.activate(focus)
        release.complete(Unit)
        awaitLoaded(pipeline, 7)

        assertEquals(1, calls.get())
        pipeline.cancelAndJoin()
    }

    @Test
    fun loadedEntriesUseThirtyEntryLruAndEvictLeastRecentlyUsed() = runBlocking {
        val identity = catalogIdentity()
        val pipeline = pipeline(identity) { media -> jpeg(media.locator.objectHandle) }

        for (handle in 1L..30L) {
            pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, handle)))
            awaitLoaded(pipeline, handle)
        }
        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 1L)))
        awaitLoaded(pipeline, 1L)
        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 31L)))
        awaitLoaded(pipeline, 31L)

        assertEquals(30, pipeline.loadedCacheSize)
        assertNull(pipeline.cachedBytes(2L))
        assertTrue(pipeline.cachedBytes(1L) != null)
        pipeline.cancelAndJoin()
    }

    @Test
    fun metadataChangeRetransformsCachedBytesWithoutReadingCameraAgain() = runBlocking {
        val identity = catalogIdentity()
        val calls = AtomicInteger()
        var transforms = 0
        val pipeline = CameraGalleryHDPreviewPipeline(
            catalogIdentity = identity,
            loader = { media ->
                calls.incrementAndGet()
                jpeg(media.locator.objectHandle)
            },
            isCurrentCatalog = { true },
            classifyFailure = { CameraGalleryHDPreviewFailureDisposition.ITEM },
            onTerminalFailure = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            decodeRuntime = CameraGalleryDecodeRuntime(
                decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
                isCurrentCatalog = { true },
                displayTransformer = { decoded, _, _, _ ->
                    transforms += 1
                    decoded
                },
            ),
        )

        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 1, 1)))
        awaitLoaded(pipeline, 1)
        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 1, 2)))
        awaitState(pipeline, 1) {
            it is CameraGalleryHDPreviewLoadState.Loaded && it.displayMetadata.orientation == 2
        }

        assertEquals(2, transforms)
        assertEquals(1, calls.get())
        pipeline.cancelAndJoin()
    }

    @Test
    fun itemFailureIsPublishedAndRetryCanRecover() = runBlocking {
        val identity = catalogIdentity()
        val attempts = AtomicInteger()
        val pipeline = pipeline(identity) {
            if (attempts.incrementAndGet() == 1) error("preview failed")
            jpeg(4)
        }
        val focus = CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 8))

        pipeline.activate(focus)
        awaitState(pipeline, 8) { it is CameraGalleryHDPreviewLoadState.Failed }
        pipeline.retry(8L)
        awaitLoaded(pipeline, 8L)

        assertEquals(2, attempts.get())
        pipeline.cancelAndJoin()
    }

    @Test
    fun suspendCancelsInFlightRequestSilentlyAndCancelAndJoinIsIdempotent() = runBlocking {
        val identity = catalogIdentity()
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val pipeline = pipeline(identity) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled.set(true)
                throw error
            }
            jpeg(1)
        }
        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 9)))
        started.await()

        pipeline.suspendLoading()
        pipeline.cancelAndJoin()
        pipeline.cancelAndJoin()

        assertTrue(cancelled.get())
        assertFalse(pipeline.state.value.entries[9L] is CameraGalleryHDPreviewLoadState.Failed)
    }

    @Test
    fun staleCatalogResultIsDroppedBeforeItCanEnterCache() = runBlocking {
        val identity = catalogIdentity()
        val current = AtomicBoolean(true)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pipeline = pipeline(identity, isCurrentCatalog = { current.get() }) {
            started.complete(Unit)
            release.await()
            jpeg(5)
        }
        pipeline.activate(CameraGalleryHDPreviewFocus(CameraGalleryHDPreviewMode.LIST, media(identity, 10)))
        started.await()
        current.set(false)
        release.complete(Unit)
        delay(20)

        assertNull(pipeline.cachedBytes(10L))
        assertFalse(pipeline.state.value.entries[10L] is CameraGalleryHDPreviewLoadState.Loaded)
        pipeline.cancelAndJoin()
    }

    @Test
    fun terminalFailureLatchesOnceAndBlocksRetryResumeAndReactivation() = runBlocking {
        val identity = catalogIdentity()
        val calls = AtomicInteger()
        val terminal = AtomicReference<CameraGalleryHDPreviewTerminalFailure?>()
        val pipeline = pipeline(
            identity = identity,
            classifyFailure = { CameraGalleryHDPreviewFailureDisposition.TERMINAL },
            onTerminalFailure = { failure -> terminal.compareAndSet(null, failure) },
        ) {
            calls.incrementAndGet()
            error("transport lost")
        }
        val focus = CameraGalleryHDPreviewFocus(
            mode = CameraGalleryHDPreviewMode.FULLSCREEN,
            current = media(identity, 11),
            next = media(identity, 12),
            previous = media(identity, 13),
        )

        pipeline.activate(focus)
        awaitState(pipeline, 11) { it is CameraGalleryHDPreviewLoadState.Failed }
        pipeline.retry(11L)
        pipeline.resume()
        pipeline.activate(focus)
        delay(20)

        assertEquals(1, calls.get())
        assertEquals("transport lost", terminal.get()?.message)
        assertTrue(pipeline.state.value.terminal)
        pipeline.cancelAndJoin()
    }

    private fun pipeline(
        identity: CameraCatalogIdentity,
        isCurrentCatalog: () -> Boolean = { true },
        classifyFailure: (Throwable) -> CameraGalleryHDPreviewFailureDisposition = {
            CameraGalleryHDPreviewFailureDisposition.ITEM
        },
        onTerminalFailure: (CameraGalleryHDPreviewTerminalFailure) -> Unit = {},
        loader: suspend (CameraMediaReference) -> ByteArray,
    ) = CameraGalleryHDPreviewPipeline(
        catalogIdentity = identity,
        loader = loader,
        isCurrentCatalog = isCurrentCatalog,
        classifyFailure = classifyFailure,
        onTerminalFailure = onTerminalFailure,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        decodeRuntime = CameraGalleryDecodeRuntime(
            decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
            isCurrentCatalog = { isCurrentCatalog() },
        ),
    )

    private suspend fun awaitLoaded(pipeline: CameraGalleryHDPreviewPipeline, handle: Long) {
        awaitState(pipeline, handle) { it is CameraGalleryHDPreviewLoadState.Loaded }
    }

    private suspend fun awaitState(
        pipeline: CameraGalleryHDPreviewPipeline,
        handle: Long,
        predicate: (CameraGalleryHDPreviewLoadState) -> Boolean,
    ) = withTimeout(2_000) {
        while (pipeline.state.value.entries[handle]?.let(predicate) != true) delay(1)
    }

    private fun catalogIdentity() = CameraCatalogIdentity(
        cameraID = "camera-a",
        sessionID = UUID.randomUUID(),
        catalogGeneration = 1,
        snapshotID = UUID.randomUUID(),
    )

    private fun media(
        identity: CameraCatalogIdentity,
        handle: Long,
        orientation: Int? = null,
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = identity.cameraID,
            storageIdentity = "storage",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim",
            format = 0x3801,
            size = 3,
            captureDate = "20260814",
            filename = "DSCF%04d.JPG".format(handle),
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(identity.sessionID, 1, handle),
        displayMetadata = CameraMediaDisplayMetadata(orientation = orientation),
    )

    private companion object {
        fun jpeg(value: Long) = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), value.toByte(), 0xFF.toByte(), 0xD9.toByte(),
        )
    }
}
