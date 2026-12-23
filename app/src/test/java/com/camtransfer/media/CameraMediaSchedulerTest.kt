package com.camtransfer.media

import com.camtransfer.runtime.CameraCatalogQueryIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import com.camtransfer.testing.FakeTransportScript
import java.io.OutputStream
import java.io.EOFException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMediaSchedulerTest {

    @Test
    fun schedulerEmitsTypedAdmissionAndCommandEventsWithOneRuntimeContext() = runBlocking {
        val identity = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val context = telemetryContext(identity)
        val operations = TelemetryStubTransportOperations(sink, context)
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val access = session.acquireGalleryAccess("telemetry-gallery")

        access.gateway.readThumbnail(mediaReference(42, identity.sessionID))
        access.release()

        assertEquals(
            listOf(
                CameraRuntimeEvent.MEDIA_ADMISSION_REQUESTED,
                CameraRuntimeEvent.MEDIA_ADMISSION_GRANTED,
                CameraRuntimeEvent.MEDIA_ADMISSION_RELEASED,
            ),
            sink.events.map { it.event },
        )
        assertTrue(sink.events.all { it.context === context })
        assertTrue(sink.events.all { it.evidence.handle == 42L })
        assertTrue(sink.events.all { it.evidence.commandType?.value == "READ_THUMBNAIL" })
        assertEquals(CameraRuntimeOutcome.SUCCESS, sink.events.last().evidence.outcome)
        assertEquals(1, sink.events.mapNotNull { it.correlations.commandID }.distinct().size)
    }

    @Test
    fun fatalTransportTelemetryPrecedesAuthoritativeFailurePublicationAndCarriesTypedCause() = runBlocking {
        val identity = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val causalOrder = mutableListOf<String>()
        var executionState = CameraRuntimeExecutionState.DOWNLOADING
        val original = EOFException("secret wire payload must not be rendered")
        val operations = TelemetryStubTransportOperations(
            telemetry = sink,
            telemetryContextProvider = {
                telemetryContext(identity).copy(executionState = executionState)
            },
            failure = original,
        )
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
            onTransportLost = {
                causalOrder += "failure-published"
                executionState = CameraRuntimeExecutionState.FAILED
            },
        )
        sink.onEmit = { event -> causalOrder += event.event.name }

        val propagated = runCatching {
            session.acquireGalleryAccess("fatal-telemetry").gateway.readThumbnail(
                mediaReference(43, identity.sessionID),
            )
        }.exceptionOrNull()

        assertTrue(propagated is EOFException)
        assertEquals(original.message, propagated?.message)
        assertTrue(causalOrder.indexOf(CameraRuntimeEvent.TRANSPORT_LOST.name) < causalOrder.indexOf("failure-published"))
        val lost = sink.events(CameraRuntimeEvent.TRANSPORT_LOST).single()
        assertEquals("READ_THUMBNAIL", lost.evidence.commandType?.value)
        assertEquals("END_OF_STREAM", lost.evidence.errorType?.value)
        assertEquals("WIFI_PTP", lost.evidence.transport?.value)
        assertEquals(43L, lost.evidence.handle)
        assertEquals(CameraRuntimeExecutionState.DOWNLOADING, lost.context.executionState)
        assertFalse(lost.render().contains(original.message.orEmpty()))
    }

    @Test
    fun telemetrySinkFailureDoesNotChangeMediaCommandControlFlow() = runBlocking {
        val identity = sessionIdentity()
        val context = telemetryContext(identity)
        val operations = TelemetryStubTransportOperations(
            telemetry = com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink {
                throw IllegalStateException("sink unavailable")
            },
            telemetryContext = context,
        )
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )

        val bytes = session.acquireGalleryAccess("throwing-sink").gateway.readThumbnail(
            mediaReference(44, identity.sessionID),
        )

        assertEquals(44, bytes.single().toInt())
    }

    @Test
    fun staleLeaseEmitsTypedAdmissionRejectionBeforeAnyTransportCommand() = runBlocking {
        val identity = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        val operations = TelemetryStubTransportOperations(sink, telemetryContext(identity))
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val access = session.acquireGalleryAccess("released-gallery")
        access.release()

        val failure = runCatching {
            access.gateway.readThumbnail(mediaReference(45, identity.sessionID))
        }.exceptionOrNull()

        assertTrue(failure is CameraMediaAdmissionDenied)
        assertEquals(
            listOf(CameraRuntimeEvent.MEDIA_ADMISSION_REQUESTED, CameraRuntimeEvent.MEDIA_ADMISSION_REJECTED),
            sink.events.map { it.event },
        )
        assertEquals("ADMISSION_DENIED", sink.events.last().evidence.errorType?.value)
        assertEquals(CameraRuntimeOutcome.REJECTED, sink.events.last().evidence.outcome)
    }

    @Test
    fun schedulerReadsAuthoritativeTelemetryContextForEveryEmission() = runBlocking {
        val identity = sessionIdentity()
        val sink = RecordingCameraRuntimeTelemetrySink()
        var executionState = CameraRuntimeExecutionState.DOWNLOAD_ADMITTING
        val operations = TelemetryStubTransportOperations(
            telemetry = sink,
            telemetryContextProvider = {
                telemetryContext(identity).copy(executionState = executionState)
            },
        )
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val access = session.acquireDownloadExclusiveAccess("dynamic-download") { }

        executionState = CameraRuntimeExecutionState.DOWNLOADING
        access.gateway.writeOriginal(
            mediaReference(46, identity.sessionID),
            NoOpDownloadSink,
        )

        assertEquals(
            listOf(
                CameraRuntimeExecutionState.DOWNLOADING,
                CameraRuntimeExecutionState.DOWNLOADING,
                CameraRuntimeExecutionState.DOWNLOADING,
            ),
            sink.events.map { it.context.executionState },
        )
    }

    @Test
    fun telemetryContextFailureDoesNotChangeCommandResult() = runBlocking {
        val identity = sessionIdentity()
        val operations = TelemetryStubTransportOperations(
            telemetry = RecordingCameraRuntimeTelemetrySink(),
            telemetryContextProvider = { error("telemetry context unavailable") },
        )
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )

        val bytes = session.acquireGalleryAccess("throwing-context").gateway.readThumbnail(
            mediaReference(47, identity.sessionID),
        )

        assertEquals(47, bytes.single().toInt())
    }

    @Test
    fun visibleThumbnailRunsBeforeQueuedDetails() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("preview:1")
            .enqueue("thumbnail:2", byteArrayOf(2))
            .enqueue("details:3", CameraObjectDetails(filename = "DSCF0003.JPG", size = 3))
        val fixture = schedulerFixture(script)

        val activePreview = async {
            fixture.gallery.readPreview(mediaReference(handle = 1, fixture.identity.sessionID))
        }
        script.awaitCallStarted("preview:1")
        val queuedDetails = async {
            fixture.gallery.readObjectInfo(mediaReference(handle = 3, fixture.identity.sessionID))
        }
        val queuedThumbnail = async {
            fixture.gallery.readThumbnail(mediaReference(handle = 2, fixture.identity.sessionID))
        }
        delay(20)

        script.resume("preview:1", byteArrayOf(1))
        activePreview.await()
        assertEquals(2, queuedThumbnail.await().single().toInt())
        assertEquals("DSCF0003.JPG", queuedDetails.await().filename)

        assertEquals(
            listOf("preview:1", "thumbnail:2", "details:3"),
            script.calls,
        )
        assertEquals(1, script.maxConcurrentCalls)
        script.assertExhausted()
    }

    @Test
    fun visibleThumbnailIsNotStarvedByAQueuedMetadataBacklog() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("details:1")
            .enqueue("thumbnail:9", byteArrayOf(9))
            .enqueue("details:2", CameraObjectDetails(filename = "DSCF0002.JPG", size = 2))
            .enqueue("details:3", CameraObjectDetails(filename = "DSCF0003.JPG", size = 3))
        val fixture = schedulerFixture(script)

        val firstDetail = async {
            fixture.gallery.readObjectInfo(mediaReference(handle = 1, fixture.identity.sessionID))
        }
        script.awaitCallStarted("details:1")
        val secondDetail = async {
            fixture.gallery.readObjectInfo(mediaReference(handle = 2, fixture.identity.sessionID))
        }
        val thirdDetail = async {
            fixture.gallery.readObjectInfo(mediaReference(handle = 3, fixture.identity.sessionID))
        }
        val thumbnail = async {
            fixture.gallery.readThumbnail(mediaReference(handle = 9, fixture.identity.sessionID))
        }

        script.resume("details:1", CameraObjectDetails(filename = "DSCF0001.JPG", size = 1))
        firstDetail.await()
        assertEquals(9, thumbnail.await().single().toInt())
        secondDetail.await()
        thirdDetail.await()

        assertEquals(listOf("details:1", "thumbnail:9", "details:2", "details:3"), script.calls)
        script.assertExhausted()
    }

    @Test
    fun disabledPreviewCannotSendAPhysicalRead() = runBlocking {
        val identity = sessionIdentity()
        val script = FakeTransportScript().enqueue("preview:7", byteArrayOf(1))
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults().copy(supportsHighDefinitionPreview = false),
            operations = ScriptedTransportOperations(script, identity),
        )
        val gallery = session.acquireGalleryAccess("unsupported").gateway
        assertTrue(runCatching { gallery.readPreview(mediaReference(7, identity.sessionID)) }.isFailure)
        assertTrue(script.calls.isEmpty())
    }

    @Test
    fun cancelledCommandWithClosedSocketTerminatesAdmissionOnce() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("thumbnail:7")
            .enqueue("drain:READ_THUMBNAIL", PhysicalCleanupOutcome.CLOSED)
        val identity = sessionIdentity()
        val losses = mutableListOf<CameraMediaTransportLoss>()
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = ScriptedTransportOperations(script, identity),
            onTransportLost = { losses += it },
        )
        val gallery = session.acquireGalleryAccess("cancelled").gateway
        val thumbnail = async { gallery.readThumbnail(mediaReference(7, identity.sessionID)) }
        script.awaitCallStarted("thumbnail:7")
        thumbnail.cancelAndJoin()
        val result = runCatching { gallery.readThumbnail(mediaReference(8, identity.sessionID)) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(identity, losses.single().identity)
        assertEquals(listOf("thumbnail:7", "drain:READ_THUMBNAIL"), script.calls)
    }

    @Test
    fun downloadExclusiveCancelsAndDrainsAdmittedGalleryWorkBeforeStarting() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("thumbnail:7")
            .enqueue("drain:READ_THUMBNAIL", PhysicalCleanupOutcome.DRAINED)
            .enqueue("download:7", 700L)
        val identity = sessionIdentity()
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = ScriptedTransportOperations(script, identity),
        )
        val galleryAccess = session.acquireGalleryAccess("thumbnail-pipeline")

        val thumbnail = async {
            galleryAccess.gateway.readThumbnail(mediaReference(handle = 7, identity.sessionID))
        }
        script.awaitCallStarted("thumbnail:7")

        val download = async {
            val access = session.acquireDownloadExclusiveAccess("download") {
                thumbnail.cancelAndJoin()
            }
            try {
                access.gateway.writeOriginal(
                    media = mediaReference(handle = 7, identity.sessionID),
                    sink = NoOpDownloadSink,
                )
            } finally {
                access.release()
            }
        }

        assertEquals(700L, download.await())
        thumbnail.join()
        assertTrue(thumbnail.isCancelled)
        assertEquals(
            listOf("thumbnail:7", "drain:READ_THUMBNAIL", "download:7"),
            script.calls,
        )
        assertEquals(1, script.maxConcurrentCalls)
        script.assertExhausted()
    }

    @Test
    fun reentrantGatewayCallFromTransportOperationIsRejected() = runBlocking {
        val identity = sessionIdentity()
        lateinit var gallery: GalleryMediaGateway
        val operations = object : StubTransportOperations() {
            override suspend fun queryCatalog(
                context: CameraCommandContext,
                query: CameraCatalogQuery,
            ): CameraCatalogSnapshot {
                gallery.readThumbnail(mediaReference(handle = 9, identity.sessionID))
                return CameraCatalogSnapshot(query.identity, emptyList())
            }
        }
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        gallery = session.acquireGalleryAccess("reentrant-gallery").gateway
        val catalog = session.acquireCatalogReplacementAccess("reentrant-catalog") { }

        val failure = runCatching {
            catalog.gateway.queryCatalog(
                CameraCatalogQuery(catalogIdentity(identity, "all")),
            )
        }.exceptionOrNull()

        assertTrue(failure is CameraMediaAdmissionDenied)
        assertTrue(failure?.message.orEmpty().contains("lease"))
    }

    @Test
    fun catalogRuntimeOwnedIdentityMustMatchActiveSessionBeforeTransportCall() = runBlocking {
        val script = FakeTransportScript()
        val fixture = schedulerFixture(script)
        val staleIdentity = catalogIdentity(
            fixture.identity.copy(sessionID = UUID.randomUUID()),
            fingerprint = "all",
        )

        val failure = runCatching {
            val access = fixture.session.acquireCatalogReplacementAccess("stale-catalog") { }
            try { access.gateway.queryCatalog(CameraCatalogQuery(staleIdentity)) }
            finally { access.release() }
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals(emptyList<String>(), script.calls)
    }

    @Test
    fun catalogSchedulerPreservesRuntimeOwnedQueryFenceThroughTransport() = runBlocking {
        val identity = sessionIdentity()
        val queryIdentity = catalogIdentity(identity, "all")
        var transported: CameraCatalogQueryIdentity? = null
        val operations = object : StubTransportOperations() {
            override suspend fun queryCatalog(
                context: CameraCommandContext,
                query: CameraCatalogQuery,
            ): CameraCatalogSnapshot {
                transported = query.identity
                return CameraCatalogSnapshot(query.identity, emptyList())
            }
        }
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        val access = session.acquireCatalogReplacementAccess("catalog-query-fence") { }

        val snapshot = try {
            access.gateway.queryCatalog(CameraCatalogQuery(queryIdentity))
        } finally {
            access.release()
        }

        assertSame(queryIdentity, transported)
        assertSame(queryIdentity, snapshot.identity)
    }

    @Test
    fun closeCancelsAndJoinsActiveDownloadBeforeClosingTransport() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("download:7")
            .enqueue("drain:WRITE_ORIGINAL", PhysicalCleanupOutcome.DRAINED)
            .enqueue("close", PhysicalCleanupOutcome.CLOSED)
        val identity = sessionIdentity()
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = ScriptedTransportOperations(script, identity),
        )
        val download = launch {
            val access = session.acquireDownloadExclusiveAccess("close-download") { }
            try { access.gateway.writeOriginal(mediaReference(7, identity.sessionID), NoOpDownloadSink) }
            finally { access.release() }
        }
        script.awaitCallStarted("download:7")

        assertEquals(PhysicalCleanupOutcome.CLOSED, session.close("disconnect"))

        download.join()
        assertTrue(download.isCancelled)
        assertEquals(
            listOf("download:7", "drain:WRITE_ORIGINAL", "close"),
            script.calls,
        )
    }

    @Test
    fun closedSessionRejectsNewGatewayAdmission() = runBlocking {
        val script = FakeTransportScript()
            .enqueue("close", PhysicalCleanupOutcome.CLOSED)
        val identity = sessionIdentity()
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = ScriptedTransportOperations(script, identity),
        )

        session.close("disconnect")
        val failure = runCatching {
            session.acquireGalleryAccess("closed-gallery").gateway.readThumbnail(mediaReference(1, identity.sessionID))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("closed"))
        assertFalse(script.calls.contains("thumbnail:1"))
    }

    @Test
    fun fatalPtpIoPublishesTypedTransportLossOnceAndClosesFurtherAdmission() = runBlocking {
        val identity = sessionIdentity()
        val losses = mutableListOf<CameraMediaTransportLoss>()
        var previewCalls = 0
        var thumbnailCalls = 0
        val operations = object : StubTransportOperations() {
            override suspend fun readPreview(
                context: CameraCommandContext,
                media: CameraMediaReference,
            ): ByteArray {
                previewCalls += 1
                throw EOFException("PTP socket closed")
            }

            override suspend fun readThumbnail(
                context: CameraCommandContext,
                media: CameraMediaReference,
            ): ByteArray {
                thumbnailCalls += 1
                return byteArrayOf(1)
            }
        }
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
            onTransportLost = { losses += it },
        )

        val first = runCatching {
            session.acquireGalleryAccess("fatal-preview").gateway.readPreview(mediaReference(1, identity.sessionID))
        }.exceptionOrNull()
        val second = runCatching {
            session.acquireGalleryAccess("fatal-thumb").gateway.readThumbnail(mediaReference(2, identity.sessionID))
        }.exceptionOrNull()

        assertTrue(first is EOFException)
        assertTrue(second is IllegalStateException)
        assertEquals(1, previewCalls)
        assertEquals(0, thumbnailCalls)
        assertEquals(1, losses.size)
        assertEquals(identity, losses.single().identity)
        assertEquals(CameraMediaCommandOperation.READ_PREVIEW, losses.single().operation)
        assertEquals(CameraMediaTransportCauseKind.END_OF_STREAM, losses.single().causeKind)
        assertTrue(losses.single().commandID.toString().isNotBlank())
    }

    @Test
    fun fatalCommandWaitsForAuthoritativeTransportLossPublicationBeforePropagatingOriginalCause() = runBlocking {
        val identity = sessionIdentity()
        val notificationStarted = kotlinx.coroutines.CompletableDeferred<CameraMediaTransportLoss>()
        val failurePublished = kotlinx.coroutines.CompletableDeferred<Unit>()
        val original = EOFException("terminal PTP EOF")
        val operations = object : StubTransportOperations() {
            override suspend fun readPreview(
                context: CameraCommandContext,
                media: CameraMediaReference,
            ): ByteArray = throw original
        }
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
            onTransportLost = { loss ->
                notificationStarted.complete(loss)
                failurePublished.await()
            },
        )

        val command = async {
            runCatching {
                session.acquireGalleryAccess("ordered-fatal").gateway.readPreview(
                    mediaReference(9, identity.sessionID),
                )
            }.exceptionOrNull()
        }
        val loss = notificationStarted.await()

        assertFalse(command.isCompleted)
        assertEquals(identity.sessionID, loss.identity.sessionID)
        assertEquals(identity.generation, loss.identity.generation)
        assertEquals(CameraMediaCommandOperation.READ_PREVIEW, loss.operation)
        assertEquals(CameraMediaTransportCauseKind.END_OF_STREAM, loss.causeKind)
        assertSame(original, loss.cause)
        failurePublished.complete(Unit)
        val propagated = command.await()
        assertTrue(propagated is EOFException)
        assertEquals(original.message, propagated?.message)
    }

    private suspend fun schedulerFixture(script: FakeTransportScript): SchedulerFixture {
        val identity = sessionIdentity()
        val operations = ScriptedTransportOperations(script, identity)
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        return SchedulerFixture(
            identity = identity,
            session = session,
            gallery = session.acquireGalleryAccess("scheduler-test-gallery").gateway,
        )
    }

    private data class SchedulerFixture(
        val session: ActiveCameraSession,
        val identity: CameraSessionIdentity,
        val gallery: GalleryMediaGateway,
    )

    private inner class ScriptedTransportOperations(
        private val script: FakeTransportScript,
        private val identity: CameraSessionIdentity,
    ) : StubTransportOperations() {
        override suspend fun readObjectInfo(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): CameraObjectDetails = script.execute("details:${media.locator.objectHandle}")

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = script.execute("thumbnail:${media.locator.objectHandle}")

        override suspend fun readPreview(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = script.execute("preview:${media.locator.objectHandle}")

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = script.execute("download:${media.locator.objectHandle}")

        override suspend fun drainCancelledCommand(
            context: CameraCommandContext,
        ): PhysicalCleanupOutcome = script.execute("drain:${context.operation.name}")

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot = CameraCatalogSnapshot(query.identity, emptyList())

        override suspend fun close(reason: String): PhysicalCleanupOutcome =
            script.execute("close")
    }

    private open class StubTransportOperations : CameraTransportOperations {
        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot = error("not scripted")

        override suspend fun readObjectInfo(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): CameraObjectDetails = error("not scripted")

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not scripted")

        override suspend fun readPreview(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not scripted")

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not scripted")

        override suspend fun writeCompressed(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not scripted")

        override suspend fun drainCancelledCommand(
            context: CameraCommandContext,
        ): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED

        override suspend fun close(reason: String): PhysicalCleanupOutcome =
            PhysicalCleanupOutcome.CLOSED
    }

    private class TelemetryStubTransportOperations(
        override val telemetry: com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink,
        override val telemetryContextProvider: () -> CameraRuntimeTelemetryContext,
        private val failure: Throwable? = null,
    ) : StubTransportOperations(), CameraTransportTelemetrySource {
        constructor(
            telemetry: com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink,
            telemetryContext: CameraRuntimeTelemetryContext,
            failure: Throwable? = null,
        ) : this(telemetry, { telemetryContext }, failure)

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray {
            failure?.let { throw it }
            return byteArrayOf(media.locator.objectHandle.toByte())
        }

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = media.locator.objectHandle
    }

    private fun telemetryContext(identity: CameraSessionIdentity) = CameraRuntimeTelemetryContext(
        sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
        generation = identity.generation,
        executionState = CameraRuntimeExecutionState.GALLERY_READY,
    )

    private object NoOpDownloadSink : CameraDownloadSink {
        override suspend fun <T> withOutputStream(
            block: suspend (OutputStream) -> T,
        ): T = block(OutputStream.nullOutputStream())
    }

    private fun sessionIdentity(): CameraSessionIdentity = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-x-t5",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 1,
    )

    private fun mediaReference(
        handle: Long,
        sessionID: UUID,
    ): CameraMediaReference = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = "camera-x-t5",
            storageIdentity = "storage-1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 1024,
            captureDate = "20260802T100000",
            filename = "DSCF%04d.JPG".format(handle),
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(
            sessionID = sessionID,
            storageID = 1,
            objectHandle = handle,
        ),
    )

    private fun catalogIdentity(
        identity: CameraSessionIdentity,
        fingerprint: String,
    ): CameraCatalogQueryIdentity = CameraCatalogQueryIdentity(
            cameraID = identity.cameraID,
            sessionID = identity.sessionID,
            queryID = UUID.randomUUID(),
            queryFingerprint = fingerprint,
    )

}
