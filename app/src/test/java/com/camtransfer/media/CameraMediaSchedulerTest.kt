package com.camtransfer.media

import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.testing.FakeTransportScript
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMediaSchedulerTest {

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
    fun downloadExclusiveCancelsAndDrainsAdmittedGalleryWorkBeforeStarting() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("thumbnail:7")
            .enqueue("drain:READ_THUMBNAIL", PhysicalCleanupOutcome.DRAINED)
            .enqueue("download:7", 700L)
        val fixture = schedulerFixture(script)

        val thumbnail = async {
            fixture.gallery.readThumbnail(mediaReference(handle = 7, fixture.identity.sessionID))
        }
        script.awaitCallStarted("thumbnail:7")

        val download = async {
            fixture.download.writeOriginal(
                media = mediaReference(handle = 7, fixture.identity.sessionID),
                sink = NoOpDownloadSink,
            )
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
                return catalogSnapshot(identity, query.fingerprint)
            }
        }
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        gallery = session.galleryGateway

        val failure = runCatching {
            session.catalogGateway.queryCatalog(
                CameraCatalogQuery(catalogIdentity(identity, "all")),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("reentrant"))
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
            fixture.catalog.queryCatalog(CameraCatalogQuery(staleIdentity))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals(emptyList<String>(), script.calls)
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
            session.downloadGateway.writeOriginal(
                mediaReference(7, identity.sessionID),
                NoOpDownloadSink,
            )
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
            session.galleryGateway.readThumbnail(mediaReference(1, identity.sessionID))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("closed"))
        assertFalse(script.calls.contains("thumbnail:1"))
    }

    private fun schedulerFixture(script: FakeTransportScript): SchedulerFixture {
        val identity = sessionIdentity()
        val operations = ScriptedTransportOperations(script, identity)
        val session = ActiveCameraSession.create(
            identity = identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
        )
        return SchedulerFixture(
            identity = identity,
            catalog = session.catalogGateway,
            gallery = session.galleryGateway,
            download = session.downloadGateway,
        )
    }

    private data class SchedulerFixture(
        val identity: CameraSessionIdentity,
        val catalog: CatalogMediaGateway,
        val gallery: GalleryMediaGateway,
        val download: DownloadMediaGateway,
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

    private fun catalogSnapshot(
        identity: CameraSessionIdentity,
        fingerprint: String,
    ): CameraCatalogSnapshot = CameraCatalogSnapshot(
        identity = catalogIdentity(identity, fingerprint),
        media = emptyList(),
    )

    private fun catalogIdentity(
        identity: CameraSessionIdentity,
        fingerprint: String,
    ): CameraCatalogIdentity = CameraCatalogIdentity(
            cameraID = identity.cameraID,
            sessionID = identity.sessionID,
            catalogGeneration = 1,
            snapshotID = UUID.randomUUID(),
            queryFingerprint = fingerprint,
    )

}
