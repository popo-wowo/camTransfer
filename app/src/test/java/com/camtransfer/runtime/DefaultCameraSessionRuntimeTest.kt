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
import com.camtransfer.download.DownloadTransferMode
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
import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import java.io.OutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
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
    fun reducerIgnoresStaleConnectionAndCatalogEvents() {
        val currentSession = sessionIdentity("camera-current", generation = 8)
        val currentExecution = executionSnapshot(currentSession, revision = 2)
        val current = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(currentSession),
            connection = currentExecution,
        )
        val staleSession = sessionIdentity("camera-current", generation = 7)
        val staleExecution = executionSnapshot(staleSession, revision = 9)
        val staleCatalog = CameraCatalogIdentity(
            cameraID = staleSession.cameraID,
            sessionID = staleSession.sessionID,
            catalogGeneration = 1,
            snapshotID = UUID.randomUUID(),
            queryFingerprint = "stale",
        )

        val afterConnection = CameraRuntimeReducer.reduce(
            current,
            CameraRuntimeEvent.ConnectionExecutionChanged(staleExecution, admitted = true),
        )
        val afterCatalog = CameraRuntimeReducer.reduce(
            afterConnection,
            CameraRuntimeEvent.GalleryPublished(staleCatalog, staleSession.generation),
        )

        assertEquals(current, afterConnection)
        assertEquals(current, afterCatalog)
    }

    @Test
    fun catalogEventsCannotChangeConnectionExecution() {
        val session = sessionIdentity("camera-current", generation = 4)
        val execution = executionSnapshot(session, revision = 3)
        val current = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(session),
            connection = execution,
        )

        val loading = CameraRuntimeReducer.reduce(
            current,
            CameraRuntimeEvent.CatalogLoading(session, generation = 1),
        )

        assertEquals(execution, loading.connection)
        assertFalse(loading.galleryReady)
    }

    @Test
    fun pairAndConnectFailurePublishesSessionFailureForAttemptIdentity() = runBlocking {
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    val failure = CameraConnectionFailure(
                        CameraConnectionFailureKind.PAIRING_REJECTED,
                        CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                        "pair rejected",
                    )
                    context.publishConnectionExecution(
                        executionSnapshot(context.identity, revision = 1).copy(firstFailure = failure),
                    )
                    throw IllegalStateException("connect failed")
                }
            }),
            sink = NoOpSink,
            pairNewCamera = { "camera-paired" },
        )

        runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-failed", "pair"))

        val failed = runtime.snapshot.value.session as CameraSessionState.Failed
        assertEquals("camera-paired", failed.identity?.cameraID)
        assertEquals(
            runtime.snapshot.value.connection?.connectionSessionID,
            failed.identity?.sessionID,
        )
        runtime.close()
    }

    @Test
    fun pairNewCameraFailurePublishesVisibleFailureWithoutInventingSessionIdentity() = runBlocking {
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = { error("pairing startup failed") },
        )

        val result = runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-start-failed", "pair"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        val failed = runtime.snapshot.value.session as CameraSessionState.Failed
        assertNull(failed.identity)
        assertEquals(failed.issueID, runtime.snapshot.value.issueID)
        runtime.close()
    }

    @Test
    fun replacingActiveSessionAcceptsNewGenerationAndIgnoresOldTerminalEvent() = runBlocking {
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, FakeOperations())
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "replace-first", "camera-a"))
        val old = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity

        val result = runtime.send(envelope(CameraRuntimeCommand.Connect("camera-b"), "replace-second", "camera-b"))

        assertTrue(result is CameraRuntimeCommandResult.Completed)
        val current = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        assertEquals("camera-b", current.cameraID)
        assertTrue(current.generation > old.generation)
        assertEquals(
            runtime.snapshot.value,
            CameraRuntimeReducer.reduce(runtime.snapshot.value, CameraRuntimeEvent.Disconnected(old)),
        )
        runtime.close()
    }

    @Test
    fun catalogFailureIsRecoverableAndDoesNotFailTransportSession() = runBlocking {
        val operations = FakeOperations().apply {
            catalogFailure = IllegalStateException("catalog unavailable")
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "catalog-failure-connect", "camera-a"))
        val ready = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        val connection = runtime.snapshot.value.connection

        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "catalog-failure", "all"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(CameraSessionState.TransportReady(ready), runtime.snapshot.value.session)
        assertEquals(connection, runtime.snapshot.value.connection)
        assertEquals(
            CameraCatalogState.FailedRecoverable(ready, previous = null),
            runtime.snapshot.value.catalog,
        )
        assertFalse(runtime.snapshot.value.galleryReady)
        runtime.close()
    }

    @Test
    fun catalogRefreshFailureRetainsPreviousPublishedIdentityAndGallerySession() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "refresh-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("first"), "refresh-first", "first"))
        val previousGallery = requireNotNull(runtime.gallerySession.value)
        val previousIdentity = previousGallery.snapshot.identity
        operations.catalogFailure = IllegalStateException("refresh unavailable")

        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("second"), "refresh-second", "second"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        val ready = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        assertEquals(
            CameraCatalogState.FailedRecoverable(ready, previousIdentity),
            runtime.snapshot.value.catalog,
        )
        assertTrue(previousGallery === runtime.gallerySession.value)
        runtime.close()
    }

    @Test
    fun connectionExecutionObserverOnlyEnqueuesMailboxEvents() {
        val source = File("src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt").readText()
        val observerBody = source
            .substringAfter("private suspend fun connectMutation")
            .substringBefore("private fun previousCatalogIdentity")

        assertTrue(observerBody.contains("mutation.connect"))
        assertTrue(observerBody.contains("eventMailbox.trySend"))
        assertFalse(observerBody.contains("publish("))
    }

    @Test
    fun connectionExecutionIsObservableWhileConnectCommandIsStillSuspended() = runBlocking {
        val connectGate = CompletableDeferred<Unit>()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    context.publishConnectionExecution(executionSnapshot(context.identity, revision = 1))
                    connectGate.await()
                    preparedOrchestrator(context, FakeOperations()).connect()
                }
            }),
            sink = NoOpSink,
        )

        val pending = async {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-live"), "live-connect", "camera-live"))
        }
        withTimeout(1_000) {
            while (runtime.snapshot.value.connection?.currentBarrier != CameraConnectionBarrier.IDENTITY_RESOLVED) delay(1)
        }

        assertFalse(pending.isCompleted)
        assertTrue(runtime.snapshot.value.session is CameraSessionState.Connecting)
        connectGate.complete(Unit)
        assertTrue(pending.await() is CameraRuntimeCommandResult.Completed)
        runtime.close()
    }

    @Test
    fun retryAfterFailedGenerationAcceptsTheRealMutationExecutionIdentity() = runBlocking {
        var attempt = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    attempt += 1
                    context.publishConnectionExecution(executionSnapshot(context.identity, revision = 1))
                    if (attempt == 1) throw IllegalStateException("first failed")
                    preparedOrchestrator(context, FakeOperations()).connect()
                }
            }),
            sink = NoOpSink,
        )

        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "first-generation", "first"))
        val second = runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "second-generation", "second"))

        assertTrue(second is CameraRuntimeCommandResult.Completed)
        val ready = runtime.snapshot.value.session as CameraSessionState.TransportReady
        assertEquals(ready.identity.generation, runtime.snapshot.value.connection?.generation)
        assertEquals(ready.identity.sessionID, runtime.snapshot.value.connection?.connectionSessionID)
        runtime.close()
    }

    @Test
    fun connectionFailurePublishesFirstFailureWithoutGalleryReady() = runBlocking {
        val failure = CameraConnectionFailure(
            kind = CameraConnectionFailureKind.PTP_INIT_REJECTED,
            barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            detail = "init rejected",
        )
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    context.publishConnectionExecution(
                        executionSnapshot(context.identity, revision = 2).copy(firstFailure = failure),
                    )
                    throw IllegalStateException("connect failed")
                }
            }),
            sink = NoOpSink,
        )

        val result = runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "failed-connect", "camera-a"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertTrue(runtime.snapshot.value.session is CameraSessionState.Failed)
        assertEquals(
            runtime.snapshot.value.connection?.connectionSessionID,
            (runtime.snapshot.value.session as CameraSessionState.Failed).identity?.sessionID,
        )
        assertEquals(failure, runtime.snapshot.value.connection?.firstFailure)
        assertFalse(runtime.snapshot.value.galleryReady)
        runtime.close()
    }

    @Test
    fun commandReplayAfterRuntimeReconstructionDoesNotRepeatSideEffect() = runBlocking {
        val operations = FakeOperations()
        var opens = 0
        val factory = CameraSessionFactory { context ->
            opens += 1
            preparedOrchestrator(context, operations)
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
            preparedOrchestrator(context, operations)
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
                    mode = DownloadTransferMode.ORIGINAL,
                ),
                "download",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
        assertEquals(CameraDownloadState.Completed(batchID), runtime.snapshot.value.download)
        assertEquals(1, operations.maxConcurrentCalls)

        runtime.send(envelope(CameraRuntimeCommand.Disconnect("gallery-exit"), "disconnect", "gallery-exit"))
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertNull(runtime.gallerySession.value)
        assertEquals(1, operations.closeCount)
        runtime.close()
    }

    @Test
    fun compressedManualDownloadRunsAsRuntimeOwnedChildWithoutBlockingPause() = runBlocking {
        val operations = FakeOperations().apply {
            downloadGate = CompletableDeferred()
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "connect-child", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "gallery-child", "all"))
        val batchID = UUID.randomUUID()

        val start = withTimeout(1_000) {
            runtime.send(
                envelope(
                    CameraRuntimeCommand.StartManualDownload(
                        batchID = batchID,
                        mediaKeys = listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                        mode = DownloadTransferMode.COMPRESSED,
                    ),
                    "download-child",
                    "compressed:$batchID",
                ),
            )
        }
        awaitDownloadState(runtime) { it is CameraDownloadState.Active }
        withTimeout(1_000) { while (operations.compressedWrites == 0) delay(1) }
        val pause = withTimeout(1_000) {
            runtime.send(envelope(CameraRuntimeCommand.PauseDownload(batchID), "pause-child", batchID.toString()))
        }

        assertTrue(start is CameraRuntimeCommandResult.Completed)
        assertTrue(pause is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraDownloadState.Paused(batchID), runtime.snapshot.value.download)
        assertEquals(0, operations.originalWrites)
        assertEquals(1, operations.compressedWrites)
        runtime.close()
    }

    @Test
    fun reconstructedRuntimeOffersAndConfirmsPersistedRecoveryOnANewSession() = runBlocking {
        val firstOperations = FakeOperations().apply { downloadGate = CompletableDeferred() }
        val factoryOperations = mutableListOf(firstOperations)
        val factory = CameraSessionFactory { context ->
            val operations = factoryOperations.removeFirstOrNull() ?: FakeOperations()
            preparedOrchestrator(context, operations)
        }
        val first = DefaultCameraSessionRuntime(journal, SessionMutationCoordinator(factory), sink = NoOpSink)
        first.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "recovery-connect", "camera-a"))
        val firstSessionID = (first.snapshot.value.session as CameraSessionState.TransportReady).identity.sessionID
        first.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "recovery-gallery", "all"))
        val batchID = UUID.randomUUID()
        first.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    batchID,
                    listOf(CameraRuntimeMediaKey.forMedia(firstOperations.media)),
                    DownloadTransferMode.ORIGINAL,
                ),
                "recovery-download",
                batchID.toString(),
            ),
        )
        awaitDownloadState(first) { it is CameraDownloadState.Active }
        first.send(envelope(CameraRuntimeCommand.PauseDownload(batchID), "recovery-pause", batchID.toString()))
        first.close()

        val resumedOperations = FakeOperations()
        factoryOperations += resumedOperations
        val reconstructed = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(factory),
            sink = NoOpSink,
        )
        awaitRecoveryState(reconstructed) { it is CameraRecoveryState.OfferAvailable }

        reconstructed.send(
            envelope(CameraRuntimeCommand.ConfirmRecovery(batchID), "confirm-recovery", batchID.toString()),
        )
        awaitDownloadState(reconstructed) { it is CameraDownloadState.Completed }

        val newSessionID = (reconstructed.snapshot.value.session as CameraSessionState.TransportReady).identity.sessionID
        assertFalse(firstSessionID == newSessionID)
        assertEquals(CameraRecoveryState.None, reconstructed.snapshot.value.recovery)
        assertNull(journal.findRecoverableBatch())
        reconstructed.close()
    }

    @Test
    fun pairAndConnectRunsPairingInsideRuntimeBeforeSessionMutation() = runBlocking {
        val events = mutableListOf<String>()
        val operations = FakeOperations()
        val mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
            events += "open:${context.expectedCameraID}"
            preparedOrchestrator(context, operations)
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

    private fun sessionIdentity(cameraID: String, generation: Long) = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = cameraID,
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )

    private fun executionSnapshot(
        session: CameraSessionIdentity,
        revision: Int,
    ) = CameraConnectionExecutionSnapshot(
        connectionSessionID = session.sessionID,
        generation = session.generation,
        planID = "plan",
        planRevision = revision,
        revisionHistory = emptyList(),
        matchedRuleID = "rule",
        completedBarriers = setOf(CameraConnectionBarrier.DISCOVERING),
        evidence = emptyMap(),
        currentBarrier = CameraConnectionBarrier.IDENTITY_RESOLVED,
        firstFailure = null,
    )

    private fun preparedOrchestrator(
        context: CameraSessionOpenContext,
        operations: CameraTransportOperations,
    ) = CameraConnectionOrchestratorContract {
        context.publishConnectionExecution(executionSnapshot(context.identity, revision = 1))
        PreparedCameraSession(
            identity = context.identity,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operations,
            cleanup = {},
        )
    }

    private suspend fun awaitDownloadState(
        runtime: DefaultCameraSessionRuntime,
        predicate: (CameraDownloadState) -> Boolean,
    ) = withTimeout(2_000) {
        while (!predicate(runtime.snapshot.value.download)) delay(1)
    }

    private suspend fun awaitRecoveryState(
        runtime: DefaultCameraSessionRuntime,
        predicate: (CameraRecoveryState) -> Boolean,
    ) = withTimeout(2_000) {
        while (!predicate(runtime.snapshot.value.recovery)) delay(1)
    }

    private class FakeOperations : CameraTransportOperations {
        private var concurrentCalls = 0
        var maxConcurrentCalls = 0
        var closeCount = 0
        var originalWrites = 0
        var compressedWrites = 0
        var downloadGate: CompletableDeferred<Unit>? = null
        var catalogFailure: Throwable? = null
        lateinit var session: CameraSessionIdentity
        lateinit var media: CameraMediaReference

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot {
            catalogFailure?.let { throw it }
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
            originalWrites += 1
            downloadGate?.await()
            sink.withOutputStream { it.write(byteArrayOf(1, 2, 3)); 3L }
        }

        override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
        override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
        override suspend fun writeCompressed(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = call {
            compressedWrites += 1
            downloadGate?.await()
            sink.withOutputStream { it.write(byteArrayOf(1, 2, 3)); 3L }
        }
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
