package com.camtransfer.runtime

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.download.DownloadAllocation
import com.camtransfer.download.DownloadCommitResult
import com.camtransfer.download.DownloadReconciliation
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadSinkIntent
import com.camtransfer.download.DownloadSinkType
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.RoomRuntimeJournal
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DefaultCameraSessionRuntimeTest {
    private lateinit var database: CamTransferDatabase
    private lateinit var journal: RoomRuntimeJournal

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, CamTransferDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomRuntimeJournal(database)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun commandReplayAfterRuntimeReconstructionDoesNotRepeatSideEffect() = runBlocking {
        val operations = FakeOperations()
        var opens = 0
        val factory = CameraSessionFactory { context ->
            opens += 1
            PendingCameraSession(context.expectedCameraID, CameraMediaCapabilities.wifiPtpDefaults(), operations)
        }
        val mutation = SessionMutationCoordinator(factory)
        val envelope = envelope(CameraRuntimeCommand.Connect("camera-a"), "connect-a", "camera-a")
        val first = DefaultCameraSessionRuntime(journal, mutation, sink = NoOpSink)

        val firstResult = first.send(envelope)
        first.close()
        val reconstructed = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(factory),
            sink = NoOpSink,
        )
        val replay = reconstructed.send(envelope.copy(commandID = UUID.randomUUID()))

        assertTrue(firstResult is CameraRuntimeCommandResult.Completed)
        assertTrue(replay is CameraRuntimeCommandResult.Replayed)
        assertEquals(1, opens)
        reconstructed.close()
    }

    @Test
    fun completeVerticalSliceUsesOneSessionCatalogGalleryDownloadAndDisconnect() = runBlocking {
        val operations = FakeOperations()
        val mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
            PendingCameraSession(context.expectedCameraID, CameraMediaCapabilities.wifiPtpDefaults(), operations)
        })
        val runtime = DefaultCameraSessionRuntime(journal, mutation, sink = NoOpSink)

        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "connect", "camera-a"))
        assertTrue(runtime.snapshot.value.session is CameraSessionState.TransportReady)
        assertFalse(runtime.snapshot.value.galleryReady)

        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "gallery", "all"))
        assertTrue(runtime.snapshot.value.galleryReady)
        val gallery = runtime.gallerySession.value ?: error("gallery not installed")
        assertTrue(gallery.loadThumbnail(operations.media))
        assertArrayEquals(byteArrayOf(7), gallery.thumbnails.value[1])

        val batchID = UUID.randomUUID()
        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    batchID = batchID,
                    mediaKeys = listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                ),
                "download",
                batchID.toString(),
            ),
        )
        assertEquals(CameraDownloadState.Completed(batchID), runtime.snapshot.value.download)
        assertEquals(1, operations.maxConcurrentCalls)

        runtime.send(envelope(CameraRuntimeCommand.Disconnect("gallery-exit"), "disconnect", "gallery-exit"))
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertNull(runtime.gallerySession.value)
        assertEquals(1, operations.closeCount)
        runtime.close()
    }

    @Test
    fun pairAndConnectRunsPairingInsideRuntimeBeforeSessionMutation() = runBlocking {
        val events = mutableListOf<String>()
        val operations = FakeOperations()
        val mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
            events += "open:${context.expectedCameraID}"
            PendingCameraSession(context.expectedCameraID, CameraMediaCapabilities.wifiPtpDefaults(), operations)
        })
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = mutation,
            sink = NoOpSink,
            pairNewCamera = {
                events += "pair"
                "camera-paired"
            },
        )

        runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair", "pair-new-camera"))

        assertEquals(listOf("pair", "open:camera-paired"), events)
        assertEquals(
            "camera-paired",
            (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity.cameraID,
        )
        runtime.close()
    }

    private fun envelope(
        command: CameraRuntimeCommand,
        key: String,
        fingerprint: String,
    ) = CameraRuntimeCommandEnvelope(UUID.randomUUID(), key, fingerprint, command)

    private class FakeOperations : CameraTransportOperations {
        private var concurrentCalls = 0
        var maxConcurrentCalls = 0
        var closeCount = 0
        lateinit var session: CameraSessionIdentity
        lateinit var media: CameraMediaReference

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot {
            session = context.session
            media = CameraMediaReference(
                identity = CameraMediaIdentity(
                    cameraID = session.cameraID,
                    storageIdentity = "1",
                    persistentObjectUID = null,
                    parentPathFingerprint = "dcim/100_fuji",
                    format = 0x3801,
                    size = 3,
                    captureDate = "20260802T100000",
                    filename = "DSCF0001.JPG",
                    strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
                ),
                locator = CameraMediaLocator(session.sessionID, 1, 1),
            )
            return call { CameraCatalogSnapshot(query.identity, listOf(media)) }
        }

        override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray =
            call { byteArrayOf(7) }

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = call {
            sink.withOutputStream { it.write(byteArrayOf(1, 2, 3)); 3L }
        }

        override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
        override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
        override suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
        override suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED
        override suspend fun close(reason: String): PhysicalCleanupOutcome {
            closeCount += 1
            return PhysicalCleanupOutcome.CLOSED
        }

        private suspend fun <T> call(block: suspend () -> T): T {
            concurrentCalls += 1
            maxConcurrentCalls = maxOf(maxConcurrentCalls, concurrentCalls)
            return try { block() } finally { concurrentCalls -= 1 }
        }
    }

    private object NoOpSink : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE
        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation = object : DownloadAllocation {
            override val stagingDescriptor = "content://pending/${intent.itemID}"
            override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T = block(OutputStream.nullOutputStream())
            override suspend fun commit(expectedBytes: Long) = DownloadCommitResult("content://final/${intent.itemID}", expectedBytes, null)
            override suspend fun abort() = Unit
        }

        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ) = DownloadReconciliation.Allocate
    }
}
