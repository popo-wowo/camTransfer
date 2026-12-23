package com.camtransfer.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.download.DownloadAllocation
import com.camtransfer.download.DownloadCommitResult
import com.camtransfer.download.DownloadReconciliation
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadSinkIntent
import com.camtransfer.download.DownloadSinkType
import com.camtransfer.download.DownloadTerminalOutcome
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.gallery.CameraGalleryMode
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadBatchOrigin
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CameraMediaFormat
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaTransportLoss
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.DownloadBatchJournalState
import com.camtransfer.persistence.DownloadCommitJournalRecord
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent as DiagnosticRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState as DiagnosticExecutionState
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import com.camtransfer.service.CameraForgetPairingResult
import com.camtransfer.service.CameraConnectionIssue
import com.camtransfer.service.CameraPairingIssueException
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
    fun actualRuntimeOwnerPathEmitsExecutionTransitionsAndPositiveZeroGalleryRequestEvidence() = runBlocking {
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply { this.downloadGate = downloadGate }
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
            telemetry = telemetry,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "telemetry-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "telemetry-gallery", "all"))
        val previousNavigationID = requireNotNull(runtime.navigationEffect.value).effectID
        val batchID = UUID.randomUUID()
        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    batchID,
                    listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                    DownloadTransferMode.ORIGINAL,
                ),
                "telemetry-download",
                batchID.toString(),
            ),
        )
        downloadGate.complete(Unit)
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }

        // The reducer publishes Completed before finishDownload emits the request summary.
        withTimeout(2_000) { runtime.navigationEffect.first { it != null && it.effectID > previousNavigationID } }
        val transitions = telemetry.events(DiagnosticRuntimeEvent.RUNTIME_EXECUTION_TRANSITION)
        val connecting = transitions.first { it.context.executionState == DiagnosticExecutionState.CONNECTING }
        val prepared = transitions.first { it.context.executionState == DiagnosticExecutionState.SESSION_PREPARED }
        assertEquals(prepared.context.sessionID, connecting.context.sessionID)
        assertEquals(prepared.context.generation, connecting.context.generation)
        assertTrue(transitions.any { it.context.executionState == DiagnosticExecutionState.SESSION_PREPARED })
        val installed = telemetry.events(DiagnosticRuntimeEvent.CATALOG_INSTALLED).single()
        val ready = transitions.first { it.context.executionState == DiagnosticExecutionState.GALLERY_READY }
        assertTrue(installed.correlations.catalogID != null)
        assertEquals(installed.correlations.catalogID, ready.correlations.catalogID)
        assertTrue(transitions.any { it.context.executionState == DiagnosticExecutionState.DOWNLOADING })
        val summary = telemetry.events(DiagnosticRuntimeEvent.DOWNLOAD_GALLERY_REQUEST_SUMMARY).single()
        assertEquals(0, summary.evidence.requestedCount)
        assertEquals(0, summary.evidence.acceptedCount)
        assertEquals(0, summary.evidence.rejectedCount)
        assertEquals(batchID.toString(), summary.correlations.batchID?.value)
        runtime.close()
    }

    @Test
    fun foregroundColdStartReconcilesLocalFirstAndOnlyOffersCameraRecoveryWhenBytesAreMissing() = runBlocking {
        val batchID = UUID.randomUUID()
        val itemID = UUID.randomUUID()
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID,
                "camera-a",
                DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    itemID,
                    batchID,
                    0,
                    "session:old:1",
                    null,
                    "SESSION_ONLY",
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = 3,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        var cameraFactoryCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory {
                cameraFactoryCalls += 1
                error("cold start must not create a camera session")
            }),
            NoOpSink,
        )

        runtime.setAppForeground(true)
        awaitRecoveryState(runtime) { it is CameraRecoveryState.CameraTransferRequired }

        assertEquals(0, cameraFactoryCalls)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertEquals(CameraDownloadState.Paused(batchID), runtime.snapshot.value.download)
        assertEquals(CameraRecoveryState.CameraTransferRequired(batchID, false), runtime.snapshot.value.recovery)
        val resume = CameraRuntimeCommand.ConfirmRecovery(batchID)
        assertTrue(runtime.send(envelope(resume, "weak-resume", batchID.toString())) is CameraRuntimeCommandResult.Failed)
        assertEquals(0, cameraFactoryCalls)
        val wrong = CameraRuntimeCommand.DiscardRecovery(UUID.randomUUID())
        assertTrue(runtime.send(envelope(wrong, "wrong-discard", "wrong")) is CameraRuntimeCommandResult.Failed)
        assertEquals(batchID, journal.findRecoverableBatch()?.batchID)
        val discard = CameraRuntimeCommand.DiscardRecovery(batchID)
        assertTrue(runtime.send(envelope(discard, "discard", batchID.toString())) is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraRecoveryState.None, runtime.snapshot.value.recovery)
        assertEquals(CameraDownloadState.Idle, runtime.snapshot.value.download)
        assertNull(journal.findRecoverableBatch())
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "after-discard", "camera-a"))
        assertEquals(1, cameraFactoryCalls)
        runtime.close()
    }

    @Test
    fun recoveryCannotCreateACameraSessionBeforeLocalReconcileRequiresMissingBytes() = runBlocking {
        val batchID = UUID.randomUUID()
        val itemID = UUID.randomUUID()
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID,
                "camera-a",
                DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    itemID,
                    batchID,
                    0,
                    "stable-media",
                    "stable-media",
                    "STORAGE_PATH_EXACT",
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = 3,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        var cameraFactoryCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory {
                cameraFactoryCalls += 1
                error("unconfirmed recovery must not connect")
            }),
            NoOpSink,
        )
        awaitRecoveryState(runtime) { it is CameraRecoveryState.OfferAvailable }

        val result = runtime.send(
            envelope(CameraRuntimeCommand.ConfirmRecovery(batchID), "premature-confirm", batchID.toString()),
        )

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(0, cameraFactoryCalls)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertEquals(CameraRecoveryState.OfferAvailable(batchID), runtime.snapshot.value.recovery)
        val second = runtime.send(
            envelope(CameraRuntimeCommand.ConfirmRecovery(batchID), "premature-confirm-2", batchID.toString()),
        )
        assertTrue(second is CameraRuntimeCommandResult.Failed)
        assertEquals(0, cameraFactoryCalls)
        runtime.close()
    }

    @Test
    fun confirmedCameraRecoveryFailureReturnsToUnconfirmedRequiredStateWithoutHoldingASession() = runBlocking {
        val batchID = UUID.randomUUID()
        val itemID = UUID.randomUUID()
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID,
                "camera-a",
                DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    itemID,
                    batchID,
                    0,
                    "stable-media",
                    "stable-media",
                    "STORAGE_PATH_EXACT",
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = 3,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { error("camera reconnect failed") }),
            NoOpSink,
        )
        runtime.setAppForeground(true)
        awaitRecoveryState(runtime) { it is CameraRecoveryState.CameraTransferRequired }

        val result = runtime.send(
            envelope(CameraRuntimeCommand.ConfirmRecovery(batchID), "confirmed-failure", batchID.toString()),
        )

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(CameraRecoveryState.CameraTransferRequired(batchID), runtime.snapshot.value.recovery)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertEquals(ForegroundExecutionState.NONE, runtime.snapshot.value.foregroundExecution)
        runtime.close()
    }

    @Test
    fun backgroundCancelsProviderCopyAndLeavesAResumableLocalCommitStage() = runBlocking {
        val batchID = UUID.randomUUID()
        val itemID = UUID.randomUUID()
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID,
                "camera-a",
                DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    itemID,
                    batchID,
                    0,
                    "stable-media",
                    "stable-media",
                    "STORAGE_PATH_EXACT",
                    state = DownloadItemJournalState.COMMITTING,
                    stateVersion = 0,
                    bytesTransferred = 3,
                    expectedBytes = 3,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        journal.persistDownloadCommit(
            DownloadCommitJournalRecord(
                itemID,
                "batch-0",
                DownloadSinkType.MEDIA_STORE.name,
                "Pictures/CamTransfer/DSCF0001.JPG",
                "/staging/DSCF0001.JPG",
                null,
                null,
                DownloadCommitJournalPhase.INTENT_PERSISTED,
                0,
                3,
                null,
            ),
        )
        assertTrue(
            journal.compareAndSetDownloadCommitPhase(
                itemID,
                0,
                DownloadCommitJournalPhase.STAGING_ALLOCATED,
                "/staging/DSCF0001.JPG",
                null,
                null,
                3,
                null,
            ),
        )
        assertTrue(
            journal.compareAndSetDownloadCommitPhase(
                itemID,
                1,
                DownloadCommitJournalPhase.TRANSFER_VERIFIED,
                "/staging/DSCF0001.JPG",
                null,
                null,
                3,
                null,
            ),
        )
        val copyStarted = CompletableDeferred<Unit>()
        val sink = BlockingLocalCommitSink(copyStarted)
        var cameraFactoryCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory {
                cameraFactoryCalls += 1
                error("local recovery must not connect")
            }),
            sink,
        )

        runtime.setAppForeground(true)
        copyStarted.await()
        val interleavedConnect = runtime.send(
            envelope(CameraRuntimeCommand.Connect("camera-a"), "connect-during-local", "camera-a"),
        )
        assertTrue(interleavedConnect is CameraRuntimeCommandResult.Failed)
        assertEquals(0, cameraFactoryCalls)
        assertTrue(runtime.snapshot.value.recovery is CameraRecoveryState.LocalCommitRecovering)
        runtime.setAppForeground(false)

        assertEquals(
            DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
            journal.downloadCommit(itemID)?.commitStage,
        )
        assertEquals(CameraRecoveryState.OfferAvailable(batchID), runtime.snapshot.value.recovery)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        runtime.setAppForeground(true)
        awaitRecoveryState(runtime) { it == CameraRecoveryState.None }
        assertEquals(CameraDownloadState.Completed(batchID), runtime.snapshot.value.download)
        assertEquals(0, cameraFactoryCalls)
        runtime.close()
    }

    @Test
    fun discardRecoveryCancelsLocalProviderCopyBeforeDeletingTheBatch() = runBlocking {
        val batchID = UUID.randomUUID()
        val itemID = UUID.randomUUID()
        persistRecoverableLocalCommit(batchID, itemID)
        val copyStarted = CompletableDeferred<Unit>()
        val copyCancelled = CompletableDeferred<Unit>()
        val sink = BlockingLocalCommitSink(copyStarted, copyCancelled)
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { error("discard must not connect") }),
            sink,
        )
        runtime.setAppForeground(true)
        copyStarted.await()

        val discarded = runtime.send(
            envelope(CameraRuntimeCommand.DiscardRecovery(batchID), "discard-local", batchID.toString()),
        )

        assertTrue(discarded is CameraRuntimeCommandResult.Completed)
        withTimeout(2_000) { copyCancelled.await() }
        assertNull(journal.downloadBatch(batchID))
        assertEquals(CameraRecoveryState.None, runtime.snapshot.value.recovery)
        runtime.close()
    }

    @Test
    fun closingRuntimeUnblocksAnExternalCallerWaitingForAQueuedCommand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { error("must not connect") }),
            sink = NoOpSink,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { runtime.send(envelope(CameraRuntimeCommand.Connect("a"), "closed", "a")) }
        }
        runtime.close()
        assertTrue(caller.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
        val late = runCatching { runtime.setAppForeground(true) }
        assertTrue(late.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun preparedMetadataOwnsLazyJobCreationUntilStart() = runBlocking {
        var factoryCalls = 0
        var externalAlias: kotlinx.coroutines.Job? = null
        var starts = 0
        val prepared = PreparedMetadataExpansion.fromLazyJobFactory {
            factoryCalls += 1
            launch(start = CoroutineStart.LAZY) { starts += 1 }.also { externalAlias = it }
        }

        assertEquals(0, factoryCalls)
        assertNull(externalAlias)
        assertEquals(0, starts)
        prepared.start().join()
        assertEquals(1, factoryCalls)
        assertEquals(1, starts)
    }

    @Test
    fun preparedMetadataRejectsFactoryThatReturnsStartedOrCompletedJob() = runBlocking {
        val activeStarted = CompletableDeferred<Unit>()
        val activeTerminated = CompletableDeferred<Unit>()
        val active = CoroutineScope(Dispatchers.Default).launch {
            activeStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                activeTerminated.complete(Unit)
            }
        }
        activeStarted.await()
        val activePrepared = PreparedMetadataExpansion.fromLazyJobFactory { active }
        assertTrue(runCatching { activePrepared.start() }.isFailure)
        withTimeout(2_000) { activeTerminated.await() }
        assertTrue(active.isCancelled)
        assertTrue(active.isCompleted)

        val completed = kotlinx.coroutines.Job().apply { complete() }
        val completedPrepared = PreparedMetadataExpansion.fromLazyJobFactory { completed }
        assertTrue(runCatching { completedPrepared.start() }.isFailure)

        val cancelled = kotlinx.coroutines.Job().apply { cancel() }
        val cancelledPrepared = PreparedMetadataExpansion.fromLazyJobFactory { cancelled }
        assertTrue(runCatching { cancelledPrepared.start() }.isFailure)
        assertTrue(cancelled.isCompleted)
    }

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
    fun pairNewCameraFailurePublishesTypedStartupIssueWithoutInventingSessionIdentity() = runBlocking {
        val issue = CameraConnectionIssue.staleSystemBond("X-T5")
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = { throw CameraPairingIssueException(issue) },
        )

        val result = runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-start-failed", "pair"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        val failed = runtime.snapshot.value.session as CameraSessionState.Failed
        assertNull(failed.identity)
        assertEquals(failed.issueID, runtime.snapshot.value.issueID)
        assertEquals(issue, runtime.snapshot.value.startupIssue)
        runtime.close()
    }

    @Test
    fun rememberedConnectionRunsRegistrationConsistencyGateBeforeOpeningTransport() = runBlocking {
        val issue = CameraConnectionIssue.pairingRegistrationOutOfSync("camera-a")
        var factoryCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory {
                factoryCalls += 1
                error("must not open")
            }),
            sink = NoOpSink,
            connectionPreflight = { cameraID ->
                assertEquals("camera-a", cameraID)
                throw CameraPairingIssueException(issue)
            },
        )

        val result = runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "preflight", "camera-a"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(0, factoryCalls)
        assertEquals(issue, runtime.snapshot.value.startupIssue)
        runtime.close()
    }

    @Test
    fun explicitForgetCapturesTargetAndDuplicateConfirmationDoesNotExecuteTwice() = runBlocking {
        var resetCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            forgetPairingAction = { id, revision ->
                assertEquals("camera-A", id)
                assertEquals(9L, revision)
                resetCalls += 1
                CameraForgetPairingResult.FORGOTTEN
            },
        )

        val command = CameraRuntimeCommand.ForgetPairing("camera-A", 9)
        val result = runtime.send(envelope(command, "forget-A-9", command.fingerprint))
        val replay = runtime.send(envelope(command, "forget-A-9", command.fingerprint))
        assertTrue(replay is CameraRuntimeCommandResult.Replayed)

        assertTrue(result is CameraRuntimeCommandResult.Completed)
        assertEquals(1, resetCalls)
        assertEquals(CameraRuntimeSnapshot.initial(), runtime.snapshot.value)
        runtime.close()
    }

    @Test
    fun forgettingAnotherCameraDuringGallerySessionDoesNotDisconnectOrDelete() = runBlocking {
        var forgetCalls = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, FakeOperations()) }),
            sink = NoOpSink,
            forgetPairingAction = { _, _ ->
                forgetCalls++
                CameraForgetPairingResult.FORGOTTEN
            },
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-B"), "connect-B", "camera-B"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "gallery-B", "all"))
            val session = runtime.snapshot.value
            val command = CameraRuntimeCommand.ForgetPairing("camera-A", 1)
            val busy = runtime.send(envelope(command, "forget-A", command.fingerprint))
            assertEquals("SESSION_BUSY", (busy as CameraRuntimeCommandResult.Completed).resultReference)
            assertEquals(session, runtime.snapshot.value)
            runtime.send(envelope(CameraRuntimeCommand.Disconnect("user-cancel"), "cancel-B", "cancel"))
            assertEquals(0, forgetCalls)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun pairingPublishesConnectingStateBeforeTheBleScanCompletes() = runBlocking {
        val scanStarted = CompletableDeferred<Unit>()
        val finishScan = CompletableDeferred<Unit>()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                scanStarted.complete(Unit)
                finishScan.await()
                throw CameraPairingIssueException(CameraConnectionIssue.pairingAckPending())
            },
        )

        val result = async {
            runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-visible-scan", "pair"))
        }
        scanStarted.await()

        assertEquals(ForegroundExecutionState.CONNECTING, runtime.snapshot.value.foregroundExecution)
        assertEquals(CameraPairingState.SCANNING, runtime.snapshot.value.pairing)

        finishScan.complete(Unit)
        result.await()
        runtime.close()
    }

    @Test
    fun duplicateFreshPairingWhileAwaitingConfirmationDoesNotScanAgain() = runBlocking {
        var scanCount = 0
        val issue = CameraConnectionIssue.pairingAckPending()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                scanCount += 1
                throw CameraPairingIssueException(issue)
            },
        )

        val first = runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-first", "pair"))
        val duplicate = runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-duplicate", "pair"))

        assertTrue(first is CameraRuntimeCommandResult.Failed)
        assertTrue(duplicate is CameraRuntimeCommandResult.Failed)
        assertEquals(1, scanCount)
        assertEquals(issue, runtime.snapshot.value.startupIssue)
        runtime.close()
    }

    @Test
    fun disconnectCancelsAnInFlightPairingScanAndReturnsRuntimeToIdle() = runBlocking {
        val scanStarted = CompletableDeferred<Unit>()
        var pairingCleanupCount = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                scanStarted.complete(Unit)
                awaitCancellation()
            },
            cancelPairing = { pairingCleanupCount += 1 },
        )

        val pairing = async {
            runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-cancel", "pair"))
        }
        scanStarted.await()
        runtime.requestConnectionCancellation()
        val disconnected = runtime.send(
            envelope(CameraRuntimeCommand.Disconnect("user-cancel"), "disconnect-cancel", "user-cancel"),
        )

        assertTrue(pairing.await() is CameraRuntimeCommandResult.Failed)
        assertTrue(disconnected is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraRuntimeSnapshot.initial(), runtime.snapshot.value)
        assertTrue(pairingCleanupCount >= 1)
        runtime.close()
    }

    @Test
    fun cancellationAsSoonAsScanningIsVisibleFinishesWithoutWaitingForScanTimeout() = runBlocking {
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                awaitCancellation()
            },
        )
        val cancelOnScanning = launch {
            runtime.snapshot.filter { it.pairing == CameraPairingState.SCANNING }.first()
            runtime.requestConnectionCancellation()
        }
        val result = withTimeout(1_000) {
            runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-race", "pair"))
        }
        cancelOnScanning.join()
        assertTrue(result is CameraRuntimeCommandResult.Failed)
        runtime.close()
    }

    @Test
    fun anIsolatedCancellationDoesNotPoisonTheNextPairingAttempt() = runBlocking {
        var attempts = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                attempts += 1
                throw CameraPairingIssueException(CameraConnectionIssue.pairingAckPending())
            },
        )

        runtime.requestConnectionCancellation()
        runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-after-isolated-cancel", "pair"))

        assertEquals(1, attempts)
        runtime.close()
    }

    @Test
    fun cancellationInterruptsTheWifiPtpConnectAttemptBeforeQueuedDisconnect() = runBlocking {
        val connectStarted = CompletableDeferred<Unit>()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(
                CameraSessionFactory {
                    CameraConnectionOrchestratorContract {
                        connectStarted.complete(Unit)
                        awaitCancellation()
                    }
                },
            ),
            sink = NoOpSink,
        )

        val connecting = async {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "connect-cancel", "camera-a"))
        }
        connectStarted.await()
        runtime.requestConnectionCancellation()
        val connectResult = withTimeout(1_000) { connecting.await() }
        val disconnected = withTimeout(1_000) {
            runtime.send(
                envelope(CameraRuntimeCommand.Disconnect("user-cancel"), "disconnect-connect-cancel", "user-cancel"),
            )
        }

        assertTrue(connectResult is CameraRuntimeCommandResult.Failed)
        assertTrue(disconnected is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraRuntimeSnapshot.initial(), runtime.snapshot.value)
        runtime.close()
    }

    @Test
    fun disconnectClearsTheSurvivingHandshakeWhileAwaitingConfirmation() = runBlocking {
        var pairingCleanupCount = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = {
                throw CameraPairingIssueException(CameraConnectionIssue.pairingAckPending())
            },
            cancelPairing = { pairingCleanupCount += 1 },
        )

        runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-awaiting", "pair"))
        runtime.requestConnectionCancellation()
        val disconnected = runtime.send(
            envelope(CameraRuntimeCommand.Disconnect("user-cancel"), "disconnect-awaiting", "user-cancel"),
        )

        assertTrue(disconnected is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraRuntimeSnapshot.initial(), runtime.snapshot.value)
        assertTrue(pairingCleanupCount >= 1)
        runtime.close()
    }

    @Test
    fun laterPairingCommandAttemptReplacesEarlierTypedStartupIssue() = runBlocking {
        val staleBond = CameraConnectionIssue.staleSystemBond("X-T5")
        val systemBondPending = CameraConnectionIssue.systemBondPending()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { error("must not open") }),
            sink = NoOpSink,
            pairNewCamera = { throw CameraPairingIssueException(staleBond) },
            confirmPairing = { throw CameraPairingIssueException(systemBondPending) },
        )

        runtime.send(envelope(CameraRuntimeCommand.PairAndConnect, "pair-stale", "pair-stale"))
        runtime.send(
            envelope(
                CameraRuntimeCommand.ConfirmPairingAndConnect,
                "pair-system-bond",
                "pair-system-bond",
            ),
        )

        assertEquals(systemBondPending, runtime.snapshot.value.startupIssue)
        runtime.close()
    }

    @Test
    fun confirmPairingPersistsRegistrationAndStopsAtPairedWithoutOpeningGallerySession() = runBlocking {
        val events = mutableListOf<String>()
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                events += "open:${context.expectedCameraID}"
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            pairNewCamera = {
                events += "scan"
                error("pairing scan must not restart")
            },
            confirmPairing = {
                events += "confirm"
                "camera-confirmed"
            },
        )

        val result = runtime.send(
            envelope(
                CameraRuntimeCommand.ConfirmPairingAndConnect,
                "confirm-pairing",
                "confirm-pairing",
            ),
        )

        assertTrue(result is CameraRuntimeCommandResult.Completed)
        assertEquals(listOf("confirm"), events)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertEquals(CameraPairingState.IDLE, runtime.snapshot.value.pairing)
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
    fun catalogRefreshFailureRestoresPreviousGalleryExecutionAdmissionAndPresentation() = runBlocking {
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
        assertEquals(
            CameraCatalogState.PublishedGallerySnapshot(previousIdentity),
            runtime.snapshot.value.catalog,
        )
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(previousGallery === runtime.gallerySession.value)
        assertTrue(requestThumbnail(runtime))
        assertTrue(requireNotNull(runtime.galleryPresentation.value.thumbnails.cache[1]).isNotEmpty())
        runtime.close()
    }

    @Test
    fun galleryAdmissionFailureAfterAuthoritativeQueryRestoresPreviousGallery() = runBlocking {
        val operations = FakeOperations()
        val catalogRuntime = com.camtransfer.catalog.CameraCatalogRuntime()
        var galleryPreparations = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
            catalogRuntime = catalogRuntime,
            galleryAccessPreparer = { session, ownerID ->
                galleryPreparations += 1
                if (galleryPreparations == 2) error("gallery admission failed")
                session.acquireGalleryAccess(ownerID)
            },
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "admission-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("first"), "admission-first", "first"))
        val previousGallery = requireNotNull(runtime.gallerySession.value)
        val previousIdentity = previousGallery.snapshot.identity

        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("second"), "admission-second", "second"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(CameraCatalogState.PublishedGallerySnapshot(previousIdentity), runtime.snapshot.value.catalog)
        assertEquals(previousIdentity, catalogRuntime.publishedGallery.value?.identity)
        assertTrue(previousGallery === runtime.gallerySession.value)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(requestThumbnail(runtime))
        runtime.close()
    }

    @Test
    fun metadataPreparationFailureAfterAuthoritativeQueryRestoresPreviousGallery() = runBlocking {
        val operations = FakeOperations()
        val catalogRuntime = com.camtransfer.catalog.CameraCatalogRuntime()
        var metadataPreparations = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
            catalogRuntime = catalogRuntime,
            metadataExpansionPreparer = { _, _, _ ->
                metadataPreparations += 1
                if (metadataPreparations == 2) error("metadata preparation failed")
                PreparedMetadataExpansion.testing {}
            },
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "metadata-prepare-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("first"), "metadata-prepare-first", "first"))
        val previousGallery = requireNotNull(runtime.gallerySession.value)
        val previousIdentity = previousGallery.snapshot.identity

        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("second"), "metadata-prepare-second", "second"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(CameraCatalogState.PublishedGallerySnapshot(previousIdentity), runtime.snapshot.value.catalog)
        assertEquals(previousIdentity, catalogRuntime.publishedGallery.value?.identity)
        assertTrue(previousGallery === runtime.gallerySession.value)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(requestThumbnail(runtime))
        runtime.close()
    }

    @Test
    fun replacementRollbackRestoresMetadataRevisionJoinedByCatalogAdmission() = runBlocking {
        val metadataGate = CompletableDeferred<Unit>()
        val metadataStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            catalogMedia = listOf(unresolvedMedia(1))
            objectInfoGate = metadataGate
            objectInfoStarted = metadataStarted
        }
        val catalogRuntime = com.camtransfer.catalog.CameraCatalogRuntime()
        var catalogAdmissions = 0
        var metadataPreparations = 0
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            catalogRuntime = catalogRuntime,
            catalogReplacementAccessPreparer = { session, ownerID, suspendAndJoin ->
                catalogAdmissions += 1
                if (catalogAdmissions == 2) {
                    metadataGate.complete(Unit)
                    withTimeout(2_000) {
                        while (catalogRuntime.publishedGallery.value?.metadataRevision != 1L) delay(1)
                    }
                }
                session.acquireCatalogReplacementAccess(ownerID, suspendAndJoin)
            },
            metadataExpansionPreparer = { gateway, snapshot, onSnapshot ->
                metadataPreparations += 1
                if (metadataPreparations == 2) {
                    PreparedMetadataExpansion.testing { error("fail after catalog commit") }
                } else {
                    PreparedMetadataExpansion.fromLazyJobFactory {
                        catalogRuntime.startMetadataExpansion(
                            gateway = gateway,
                            snapshot = snapshot,
                            onSnapshot = onSnapshot,
                            scope = this,
                            start = CoroutineStart.LAZY,
                        )
                    }
                }
            },
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "revision-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("first"), "revision-first", "first"))
        metadataStarted.await()

        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("second"), "revision-second", "second"))

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        val restoredCatalog = requireNotNull(catalogRuntime.publishedGallery.value)
        val restoredGallery = requireNotNull(runtime.gallerySession.value).currentSnapshot.value
        assertEquals(1L, restoredCatalog.metadataRevision)
        assertTrue(restoredCatalog === restoredGallery)
        assertEquals(restoredCatalog.identity, restoredGallery.identity)
        runtime.close()
    }

    @Test
    fun preparedMetadataDoesNotStartBeforeCatalogCommit() = runBlocking {
        val operations = FakeOperations()
        val catalogRuntime = com.camtransfer.catalog.CameraCatalogRuntime()
        var startedBeforeCommit = false
        var starts = 0
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
            catalogRuntime = catalogRuntime,
            metadataExpansionPreparer = { _, snapshot, _ ->
                PreparedMetadataExpansion.testing(
                    onStart = {
                        starts += 1
                        if (!catalogRuntime.isCurrentPublished(snapshot.identity)) startedBeforeCommit = true
                    },
                )
            },
        )

        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "lazy-metadata-connect", "camera-a"))
        val result = runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "lazy-metadata-gallery", "all"))

        assertTrue(result is CameraRuntimeCommandResult.Completed)
        assertEquals(1, starts)
        assertFalse(startedBeforeCommit)
        runtime.close()
    }

    @Test
    fun runtimeOwnsMetadataExpansionAndDisconnectCancelsIt() = runBlocking {
        val infoStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            objectInfoGate = CompletableDeferred()
            objectInfoStarted = infoStarted
            catalogMedia = listOf(unresolvedMedia(1))
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "metadata-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "metadata-gallery", "all"))
        infoStarted.await()

        runtime.send(envelope(CameraRuntimeCommand.Disconnect("test"), "metadata-disconnect", "test"))

        assertTrue(operations.objectInfoCancelled > 0)
        assertNull(runtime.gallerySession.value)
        runtime.close()
    }

    @Test
    fun manualDownloadPausesMetadataExpansionAndKeepSessionCompletionResumesIt() = runBlocking {
        val firstInfoStarted = CompletableDeferred<Unit>()
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            objectInfoGate = CompletableDeferred()
            objectInfoStarted = firstInfoStarted
            this.downloadGate = downloadGate
            catalogMedia = listOf(unresolvedMedia(1))
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "metadata-download-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "metadata-download-gallery", "all"))
        firstInfoStarted.await()
        val key = CameraRuntimeMediaKey.forMedia(requireNotNull(runtime.gallerySession.value).snapshot.media.single())
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(batchID, listOf(key), DownloadTransferMode.ORIGINAL),
                "metadata-download",
                batchID.toString(),
            ),
        )
        assertTrue(operations.objectInfoCancelled > 0)
        operations.objectInfoGate = null
        downloadGate.complete(Unit)
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
        withTimeout(2_000) {
            while (
                runtime.gallerySession.value?.snapshot?.media?.single()?.identity?.filename !=
                "resolved-1.JPG"
            ) delay(1)
        }

        assertEquals("resolved-1.JPG", runtime.gallerySession.value?.snapshot?.media?.single()?.identity?.filename)
        runtime.close()
    }

    @Test
    fun hdListViewportLoadsEveryVisibleHandleWithoutCatalogNeighbors() = runBlocking {
        val operations = FakeOperations().apply {
            catalogMedia = (1L..4L).map { unresolvedMedia(it).copy(metadataResolved = true) }
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "hd-list-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "hd-list-gallery", "all"))
            val intents = requireNotNull(runtime.galleryIntents.value)
            assertTrue(intents.submitHdViewport(listOf(4L, 2L)))
            withTimeout(2_000) {
                runtime.galleryPresentation.first { state ->
                    listOf(4L, 2L).all { state.hd?.entries?.get(it) is com.camtransfer.gallery.CameraGalleryHDPreviewLoadState.Loaded }
                }
            }
            assertEquals(listOf(4L, 2L), operations.previewReadHandles)
            assertFalse(intents.submitHdViewport(listOf(4L, 999L)))
            assertTrue(intents.exitHd())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun fullscreenUsesDisplayedNeighborsAndRejectsHandlesOutsideCatalog() = runBlocking {
        val operations = FakeOperations().apply {
            catalogMedia = (1L..5L).map { unresolvedMedia(it).copy(metadataResolved = true) }
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "hd-focus-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "hd-focus-gallery", "all"))
            val intents = requireNotNull(runtime.galleryIntents.value)
            assertTrue(intents.activateHd(2L, com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN, listOf(4L, 2L, 1L)))
            withTimeout(2_000) {
                runtime.galleryPresentation.first { state ->
                    listOf(2L, 1L, 4L).all { state.hd?.entries?.get(it) is com.camtransfer.gallery.CameraGalleryHDPreviewLoadState.Loaded }
                }
            }
            assertEquals(listOf(2L, 1L, 4L), operations.previewReadHandles)
            assertFalse(intents.activateHd(2L, com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN, listOf(2L, 999L)))
            assertFalse(intents.activateHd(2L, com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN, listOf(1L, 3L)))
            assertEquals(listOf(2L, 1L, 4L), operations.previewReadHandles)
            assertTrue(intents.exitHd())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun manualDownloadFromHdResumesHdOwnerWithoutStartingThumbnailWorker() = runBlocking {
        val holdDownload = CompletableDeferred<Unit>()
        val metadataStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            catalogMedia = listOf(
                unresolvedMedia(1).let { it.copy(
                    identity = it.identity.copy(filename = "selected.JPG", format = 0x3801, size = 3),
                    metadataResolved = true,
                ) },
                unresolvedMedia(2),
            )
            objectInfoGate = CompletableDeferred()
            objectInfoStarted = metadataStarted
            downloadGate = holdDownload
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "hd-download-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "hd-download-gallery", "all"))
            withTimeout(2_000) { metadataStarted.await() }
            val intents = requireNotNull(runtime.galleryIntents.value)
            assertTrue(intents.submitViewport(listOf(1L), 1))
            assertTrue(withTimeout(2_000) { intents.activateHd(1L, com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN) })
            val readsBeforeDownload = operations.objectInfoReads
            operations.objectInfoGate = CompletableDeferred()
            operations.objectInfoGatedHandles = setOf(2L)
            val previousNavigationID = requireNotNull(runtime.navigationEffect.value).effectID
            val catalog = requireNotNull(runtime.galleryPresentation.value.catalog)
            val batchID = UUID.randomUUID()
            val result = withTimeout(2_000) {
                runtime.send(envelope(
                    CameraRuntimeCommand.StartManualDownload(
                        batchID,
                        listOf(CameraRuntimeMediaKey.forMedia(catalog.media.first())),
                        DownloadTransferMode.ORIGINAL,
                    ),
                    "hd-download", batchID.toString(),
                ))
            }
            assertTrue(result is CameraRuntimeCommandResult.Completed)
            val suspended = withTimeout(2_000) {
                runtime.galleryPresentation.first { it.hd?.suspended == true }
            }
            assertTrue(suspended.thumbnails.isSuspended)
            assertEquals(previousNavigationID, runtime.navigationEffect.value?.effectID)
            holdDownload.complete(Unit)
            awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
            withTimeout(2_000) { runtime.navigationEffect.first { it != null && it.effectID > previousNavigationID } }
            val presentation = runtime.galleryPresentation.value
            assertEquals(catalog.identity, presentation.catalog?.identity)
            assertEquals(CameraGalleryMode.HIGH_DEFINITION_PREVIEW, presentation.mode)
            assertTrue("HD presentation must retain thumbnail suspension", presentation.thumbnails.isSuspended)
            assertFalse(requireNotNull(presentation.hd).suspended)
            assertEquals("only selected download hydration may read ObjectInfo in HD", readsBeforeDownload + 1, operations.objectInfoReads)
            operations.objectInfoGate?.complete(Unit)
            assertTrue(withTimeout(2_000) { intents.exitHd() })
        } finally {
            holdDownload.complete(Unit)
            operations.objectInfoGate?.complete(Unit)
            runtime.close()
        }
    }

    @Test
    fun rejectedEmptyManualSubmissionReleasesExclusiveAccessAndResumesGallery() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "empty-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "empty-gallery", "all"))
            val intents = withTimeout(2_000) { runtime.galleryIntents.first { it != null }!! }
            assertTrue(intents.submitViewport(listOf(1L), 1))
            val result = runtime.send(envelope(
                CameraRuntimeCommand.StartManualDownload(UUID.randomUUID(), emptyList(), DownloadTransferMode.ORIGINAL),
                "empty-download", "empty",
            ))
            assertTrue(result is CameraRuntimeCommandResult.Failed)
            assertTrue("rejected submission must restore Gallery admission", intents.submitViewport(listOf(1L), 2))
            withTimeout(2_000) {
                while (1L !in runtime.galleryPresentation.value.thumbnails.loadedHandles) delay(1)
            }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun manualDownloadAcceptsCurrentSessionObjectWithoutCrossSessionIdentity() = runBlocking {
        val operations = FakeOperations().apply {
            catalogMedia = listOf(CameraMediaReference(
                identity = CameraMediaIdentity(
                    cameraID = "camera-a", storageIdentity = null, persistentObjectUID = null,
                    parentPathFingerprint = null, format = 0x3812, size = 3,
                    captureDate = "", filename = "DSCF4516.HEIF",
                    strength = CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
                ),
                locator = CameraMediaLocator(UUID.randomUUID(), 1, 4516),
            ))
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "session-object-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "session-object-gallery", "all"))
            val gallery = withTimeout(2_000) { runtime.galleryPresentation.first { it.catalog != null }.catalog!! }
            val batchID = UUID.randomUUID()
            val result = runtime.send(envelope(
                CameraRuntimeCommand.StartManualDownload(batchID, gallery.media.map(CameraRuntimeMediaKey::forMedia), DownloadTransferMode.ORIGINAL),
                "session-object-download", batchID.toString(),
            ))
            assertTrue("live-session media must download without a recovery key: $result", result is CameraRuntimeCommandResult.Completed)
            awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
            assertEquals(1, operations.originalWrites)
            assertNull(journal.downloadItems(batchID).single().stableMediaKey)
            assertEquals(gallery.identity, runtime.galleryPresentation.value.catalog?.identity)
            assertTrue(requireNotNull(runtime.galleryIntents.value).submitViewport(listOf(4516L), 1))
            withTimeout(2_000) {
                while (4516L !in runtime.galleryPresentation.value.thumbnails.loadedHandles) delay(1)
            }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun manualDownloadKeepSessionReusesPublishedGalleryWithoutCatalogReload() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "manual-reuse-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "manual-reuse-gallery", "all"))
        assertTrue(requestThumbnail(runtime))
        val presentationBefore = runtime.galleryPresentation.value
        val catalogBefore = requireNotNull(presentationBefore.catalog).identity
        val thumbnailStateBefore = presentationBefore.thumbnails
        val key = CameraRuntimeMediaKey.forMedia(requireNotNull(runtime.gallerySession.value).snapshot.media.single())
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(batchID, listOf(key), DownloadTransferMode.ORIGINAL),
                "manual-reuse-download",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
        runtime.setAppForeground(true)

        val presentationAfter = runtime.galleryPresentation.value
        assertEquals(1, operations.queryCount)
        assertEquals(catalogBefore, presentationAfter.catalog?.identity)
        assertEquals(thumbnailStateBefore.fence, presentationAfter.thumbnails.fence)
        assertEquals(thumbnailStateBefore.loadedHandles, presentationAfter.thumbnails.loadedHandles)
        assertArrayEquals(thumbnailStateBefore.cache.getValue(1L), presentationAfter.thumbnails.cache.getValue(1L))
        assertEquals(listOf(1L), operations.thumbnailReadHandles)
        runtime.close()
    }

    @Test
    fun pausedManualDownloadResumesMetadataExpansion() = runBlocking {
        val infoStarted = CompletableDeferred<Unit>()
        val infoGate = CompletableDeferred<Unit>()
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            objectInfoGate = infoGate
            objectInfoStarted = infoStarted
            this.downloadGate = downloadGate
            catalogMedia = listOf(unresolvedMedia(1))
        }
        val runtime = DefaultCameraSessionRuntime(journal, SessionMutationCoordinator(CameraSessionFactory { context ->
            preparedOrchestrator(context, operations)
        }), sink = NoOpSink)
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "pause-meta-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "pause-meta-gallery", "all"))
        infoStarted.await()
        val key = CameraRuntimeMediaKey.forMedia(requireNotNull(runtime.gallerySession.value).snapshot.media.single())
        val batchID = UUID.randomUUID()
        runtime.send(envelope(CameraRuntimeCommand.StartManualDownload(batchID, listOf(key), DownloadTransferMode.ORIGINAL), "pause-meta-download", batchID.toString()))
        runtime.send(envelope(CameraRuntimeCommand.PauseDownload(batchID), "pause-meta", batchID.toString()))
        infoGate.complete(Unit)

        withTimeout(2_000) {
            while (
                runtime.gallerySession.value?.snapshot?.media?.single()?.identity?.filename !=
                "resolved-1.JPG"
            ) delay(1)
        }
        assertEquals("resolved-1.JPG", runtime.gallerySession.value?.snapshot?.media?.single()?.identity?.filename)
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
    fun quickDownloadNoMatchDoesNotCreateBatchAndDisconnectsWhenRequested() = runBlocking {
        val operations = FakeOperations().apply { catalogMedia = emptyList() }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        val batchID = UUID.randomUUID()

        val result = runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
                ),
                "quick-empty-disconnect",
                batchID.toString(),
            ),
        )

        assertTrue(result is CameraRuntimeCommandResult.Completed)
        assertEquals(CameraSessionState.Idle, runtime.snapshot.value.session)
        assertNull(runtime.gallerySession.value)
        assertNull(journal.downloadBatch(batchID))
        assertEquals(1, operations.queryCount)
        assertEquals(0, operations.originalWrites)
        runtime.close()
    }

    @Test
    fun quickDownloadNoMatchKeepsSessionAndInstallsFreshGallerySnapshot() = runBlocking {
        val operations = FakeOperations().apply { catalogMedia = emptyList() }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                "quick-empty-keep",
                batchID.toString(),
            ),
        )

        assertTrue(runtime.snapshot.value.session is CameraSessionState.TransportReady)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(runtime.gallerySession.value != null)
        assertNull(journal.downloadBatch(batchID))
        assertEquals(2, operations.queryCount)
        assertEquals(0, operations.originalWrites)
        runtime.close()
    }

    @Test
    fun quickDownloadCompletionDisconnectsWithoutInstallingEphemeralCatalog() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
                ),
                "quick-download-disconnect",
                batchID.toString(),
            ),
        )
        withTimeout(2_000) {
            while (runtime.snapshot.value.session != CameraSessionState.Idle) delay(1)
        }

        assertEquals(DownloadBatchOrigin.QUICK_DOWNLOAD.name, journal.downloadBatch(batchID)?.origin)
        assertNull(runtime.gallerySession.value)
        assertEquals(1, operations.queryCount)
        assertEquals(1, operations.originalWrites)
        runtime.close()
    }

    @Test
    fun quickDownloadKeepSessionPreservesGalleryUntilExplicitAuthoritativeReload() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "quick-keep-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("before-quick"), "before-quick", "before-quick"))
        val previousSnapshotID = requireNotNull(runtime.gallerySession.value).snapshot.identity.snapshotID
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                "quick-download-keep",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }

        assertTrue(runtime.snapshot.value.session is CameraSessionState.TransportReady)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertEquals(2, operations.queryCount)
        assertEquals(1, operations.originalWrites)
        assertEquals(previousSnapshotID, runtime.gallerySession.value?.snapshot?.identity?.snapshotID)

        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("explicit-reload"), "explicit-reload", "reload"))

        assertEquals(3, operations.queryCount)
        assertFalse(previousSnapshotID == runtime.gallerySession.value?.snapshot?.identity?.snapshotID)
        runtime.close()
    }

    @Test
    fun cancellingQuickDownloadOverridesDisconnectPolicyAndReturnsToGallery() = runBlocking {
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply { this.downloadGate = downloadGate }
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            telemetry = telemetry,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "cancel-quick-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "cancel-quick-gallery", "all"))
        val batchID = UUID.randomUUID()
        runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
                ),
                "cancel-quick-start",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Active }

        runtime.send(envelope(CameraRuntimeCommand.CancelDownload(batchID), "cancel-quick-stop", batchID.toString()))
        withTimeout(2_000) { while (!runtime.snapshot.value.galleryReady) delay(1) }

        assertTrue(runtime.snapshot.value.session is CameraSessionState.TransportReady)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(runtime.snapshot.value.download is CameraDownloadState.Cancelled)
        val cancelled = telemetry.events(DiagnosticRuntimeEvent.USER_CANCELLED).single()
        assertEquals(batchID.toString(), cancelled.correlations.batchID?.value)
        assertEquals(DiagnosticExecutionState.GALLERY_READY, cancelled.context.executionState)
        runtime.close()
    }

    @Test
    fun serviceDestructionEmitsSystemStopWithoutChangingCleanupControlFlow() = runBlocking {
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { error("camera must not open") }),
            sink = NoOpSink,
            telemetry = telemetry,
        )

        runtime.prepareForServiceDestruction("SERVICE_DESTROYED")

        val stopped = telemetry.events(DiagnosticRuntimeEvent.SYSTEM_STOPPED).single()
        assertEquals("none", stopped.context.sessionID.value)
        assertEquals(DiagnosticExecutionState.IDLE, stopped.context.executionState)
        runtime.close()
    }

    @Test
    fun serviceDestructionCorrelatesSystemStopToActiveDownloadBatch() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply { downloadGate = gate }
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context -> preparedOrchestrator(context, operations) }),
            sink = NoOpSink,
            telemetry = telemetry,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "stop-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "stop-gallery", "all"))
        val batchID = UUID.randomUUID()
        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    batchID,
                    listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                    DownloadTransferMode.ORIGINAL,
                ),
                "stop-download",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Active }

        runtime.prepareForServiceDestruction("SERVICE_DESTROYED")

        val stopped = telemetry.events(DiagnosticRuntimeEvent.SYSTEM_STOPPED).single()
        assertEquals(batchID.toString(), stopped.correlations.batchID?.value)
        runtime.close()
    }

    @Test
    fun cancelledQuickQueryRestoresPreviousGalleryAndMailboxAcceptsNextCommand() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "reload-fail-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("before-failure"), "before-failure", "before"))
        val previousGallery = requireNotNull(runtime.gallerySession.value)
        val previous = previousGallery.snapshot.identity
        operations.catalogFailure = kotlinx.coroutines.CancellationException("quick query cancelled")
        val batchID = UUID.randomUUID()

        val result = runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                "reload-fail-quick",
                batchID.toString(),
            ),
        )
        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(CameraCatalogState.PublishedGallerySnapshot(previous), runtime.snapshot.value.catalog)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(previousGallery === runtime.gallerySession.value)
        assertTrue(requestThumbnail(runtime))
        operations.catalogFailure = null
        val next = withTimeout(2_000) {
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("after-failure"), "after-failure", "after"))
        }
        assertTrue(next is CameraRuntimeCommandResult.Completed)
        assertTrue(runtime.snapshot.value.galleryReady)
        runtime.close()
    }

    @Test
    fun quickDownloadKeepsOldPresentationUntilExplicitReloadSuccessfullyInstalls() = runBlocking {
        val reloadGate = CompletableDeferred<Unit>()
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            this.downloadGate = downloadGate
            catalogGates[3] = reloadGate
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "fence-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("old-gallery"), "old-gallery", "old"))
        val heldOldGallery = requireNotNull(runtime.gallerySession.value)
        val oldSnapshotID = heldOldGallery.snapshot.identity.snapshotID
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = batchID,
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                "fenced-quick",
                batchID.toString(),
            ),
        )
        awaitDownloadState(runtime) { it is CameraDownloadState.Active }
        assertFalse(runtime.snapshot.value.galleryReady)
        assertTrue(heldOldGallery === runtime.gallerySession.value)
        assertFalse(requestThumbnail(runtime, awaitLoaded = false))
        downloadGate.complete(Unit)
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
        assertTrue(runtime.snapshot.value.download is CameraDownloadState.Completed)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(heldOldGallery === runtime.gallerySession.value)
        assertEquals(oldSnapshotID, runtime.gallerySession.value?.snapshot?.identity?.snapshotID)
        assertTrue(requestThumbnail(runtime, revision = 2L))

        val reload = async {
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("explicit-after-quick"), "explicit-after-quick", "reload"))
        }
        withTimeout(2_000) { while (operations.queryCount < 3) delay(1) }
        assertTrue(heldOldGallery === runtime.gallerySession.value)
        assertEquals(oldSnapshotID, runtime.gallerySession.value?.snapshot?.identity?.snapshotID)

        reloadGate.complete(Unit)
        assertTrue(reload.await() is CameraRuntimeCommandResult.Completed)
        val freshSnapshotID = requireNotNull(runtime.gallerySession.value).snapshot.identity.snapshotID
        assertFalse(oldSnapshotID == freshSnapshotID)
        runtime.close()
    }

    @Test
    fun quickDownloadEphemeralFailureRestoresOldGalleryAdmissionAndKeepsMailboxAlive() = runBlocking {
        val operations = FakeOperations().apply { catalogFailuresAt += 2 }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "ephemeral-fail-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("old"), "ephemeral-old", "old"))
        val heldOldGallery = requireNotNull(runtime.gallerySession.value)
        val previous = heldOldGallery.snapshot.identity
        val result = runtime.send(
            envelope(
                CameraRuntimeCommand.StartQuickDownload(
                    batchID = UUID.randomUUID(),
                    cameraID = "camera-a",
                    rule = CameraMediaFilterRule(formats = setOf(CameraMediaFormat.JPG)),
                    mode = DownloadTransferMode.ORIGINAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                "ephemeral-fail-quick",
                "quick",
            ),
        )

        assertTrue(result is CameraRuntimeCommandResult.Failed)
        assertEquals(
            CameraCatalogState.PublishedGallerySnapshot(previous),
            runtime.snapshot.value.catalog,
        )
        assertTrue(runtime.snapshot.value.galleryReady)
        assertTrue(heldOldGallery === runtime.gallerySession.value)
        assertTrue(requestThumbnail(runtime))
        operations.catalogFailuresAt.clear()
        val recovered = withTimeout(2_000) {
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("recovered"), "ephemeral-recovered", "recovered"))
        }
        assertTrue(recovered is CameraRuntimeCommandResult.Completed)
        assertTrue(runtime.snapshot.value.galleryReady)
        runtime.close()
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
        assertTrue(requestThumbnail(runtime))
        assertTrue(requireNotNull(runtime.galleryPresentation.value.thumbnails.cache[1]).isNotEmpty())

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
    fun runtimeNavigationEffectIsAcknowledgedOnceAndPublishesNextDestination() = runBlocking {
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, FakeOperations())
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "nav-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "nav-gallery", "all"))
        val galleryEffect = requireNotNull(runtime.navigationEffect.value)

        assertEquals(CameraRuntimeNavigationDestination.Gallery, galleryEffect.destination)
        runtime.acknowledgeNavigationEffect(galleryEffect.effectID)
        assertNull(runtime.navigationEffect.value)

        runtime.send(envelope(CameraRuntimeCommand.Disconnect("nav-home"), "nav-home", "nav-home"))
        val homeEffect = requireNotNull(runtime.navigationEffect.value)
        assertTrue(homeEffect.effectID > galleryEffect.effectID)
        assertEquals(CameraRuntimeNavigationDestination.Home, homeEffect.destination)
        runtime.close()
    }

    @Test
    fun staleGalleryIntentIsRejectedAfterDownloadAdmission() = runBlocking {
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply { this.downloadGate = downloadGate }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "intent-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "intent-gallery", "all"))
        val gateway = requireNotNull(runtime.galleryIntents.value)
        val batchID = UUID.randomUUID()

        runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    batchID = batchID,
                    mediaKeys = listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                    mode = DownloadTransferMode.ORIGINAL,
                ),
                "intent-download",
                batchID.toString(),
            ),
        )

        assertTrue(
            runtime.snapshot.value.execution is CameraExecutionState.DownloadAdmitting ||
                runtime.snapshot.value.execution is CameraExecutionState.Downloading,
        )
        assertFalse(gateway.submitViewport(listOf(operations.media.locator.objectHandle), revision = 2L))
        downloadGate.complete(Unit)
        awaitDownloadState(runtime) { it is CameraDownloadState.Completed }
        runtime.close()
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun viewportIntentUsesLatestRevisionAtSerializedDispatchAndRejectsEqualRevision() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        suspend fun send(command: CameraRuntimeCommand, key: String) =
            async(start = CoroutineStart.UNDISPATCHED) { runtime.send(envelope(command, key, key)) }
                .also { advanceUntilIdle() }
                .await()

        send(CameraRuntimeCommand.Connect("camera-a"), "revision-connect")
        send(CameraRuntimeCommand.LoadGallery("all"), "revision-gallery")
        val gateway = requireNotNull(runtime.galleryIntents.value)

        val old = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.submitViewport(listOf(operations.media.locator.objectHandle), revision = 2L)
        }
        val newest = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.submitViewport(listOf(operations.media.locator.objectHandle), revision = 3L)
        }
        advanceUntilIdle()

        assertFalse(old.await())
        assertTrue(newest.await())
        val equal = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.submitViewport(listOf(operations.media.locator.objectHandle), revision = 3L)
        }
        advanceUntilIdle()
        assertFalse(equal.await())
        runtime.close()
    }

    @Test
    fun hdModeJoinsThumbnailAndMetadataThenExitResumesOnlyLatestViewport() = runBlocking {
        val metadataStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            catalogMedia = listOf(unresolvedMedia(1), unresolvedMedia(2))
            objectInfoGate = CompletableDeferred()
            objectInfoStarted = metadataStarted
            thumbnailGate = CompletableDeferred()
            thumbnailStarted = CompletableDeferred()
            previewStarted = CompletableDeferred()
        }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        try {
            runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "mode-connect", "camera-a"))
            runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "mode-gallery", "all"))
            withTimeout(2_000) { metadataStarted.await() }
            val intents = requireNotNull(runtime.galleryIntents.value)

            assertTrue(intents.submitViewport(listOf(1L), revision = 1L))
            assertTrue(intents.submitViewport(listOf(2L), revision = 2L))
            assertTrue(
                withTimeout(2_000) { intents.activateHd(
                    1L,
                    com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN,
                ) },
            )
            withTimeout(2_000) { requireNotNull(operations.previewStarted).await() }

            assertTrue(runtime.galleryPresentation.value.thumbnails.isSuspended)
            assertTrue(operations.objectInfoCancelled > 0)
            assertEquals(CameraGalleryMode.HIGH_DEFINITION_PREVIEW, runtime.galleryPresentation.value.mode)

            operations.thumbnailReadHandles.clear()
            operations.thumbnailStarted = CompletableDeferred()
            operations.objectInfoGate = null
            val presentationAtCompletion = withContext(Dispatchers.Unconfined) {
                assertTrue(withTimeout(2_000) { intents.exitHd() })
                runtime.galleryPresentation.value
            }
            assertEquals(CameraGalleryMode.THUMBNAILS, presentationAtCompletion.mode)
            assertFalse(presentationAtCompletion.thumbnails.isSuspended)
            withTimeout(2_000) { requireNotNull(operations.thumbnailStarted).await() }
            assertEquals(CameraGalleryMode.THUMBNAILS, runtime.galleryPresentation.value.mode)
            assertEquals(listOf(2L), operations.thumbnailReadHandles)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun exitHdCompletesOnlyAfterThumbnailPresentationIsPublished() = runBlocking {
        val dispatcher = ManualDispatcher()
        val operations = FakeOperations().apply {
            catalogMedia = listOf(unresolvedMedia(1).copy(metadataResolved = true))
        }
        val synchronousJournal = object : com.camtransfer.persistence.RuntimeJournal by journal {
            override suspend fun acceptCommand(
                envelope: CameraRuntimeCommandEnvelope,
                acceptedAtEpochMillis: Long,
            ) = com.camtransfer.persistence.RuntimeCommandAdmission.Accepted(envelope.commandID)

            override suspend fun completeCommand(
                commandID: UUID,
                resultReference: String?,
                completedAtEpochMillis: Long,
            ) = Unit

            override suspend fun findRecoverableBatch() = null
        }
        val runtime = DefaultCameraSessionRuntime(
            synchronousJournal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        dispatcher.runUntilIdle()
        suspend fun <T> dispatch(block: suspend () -> T): T {
            val result = async(Dispatchers.Unconfined) { block() }
            dispatcher.runUntil { result.isCompleted }
            return result.await()
        }

        try {
            dispatch { runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "publish-connect", "camera-a")) }
            dispatch { runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "publish-gallery", "all")) }
            val intents = requireNotNull(runtime.galleryIntents.value)
            assertTrue(dispatch { intents.submitViewport(listOf(1L), revision = 1L) })
            assertTrue(
                dispatch {
                    intents.activateHd(1L, com.camtransfer.gallery.CameraGalleryHDPreviewMode.FULLSCREEN)
                },
            )
            dispatcher.runUntilIdle()
            assertEquals(CameraGalleryMode.HIGH_DEFINITION_PREVIEW, runtime.galleryPresentation.value.mode)

            val presentationAtCompletion = dispatch {
                assertTrue(intents.exitHd())
                runtime.galleryPresentation.value
            }

            assertEquals(CameraGalleryMode.THUMBNAILS, presentationAtCompletion.mode)
            assertFalse(presentationAtCompletion.thumbnails.isSuspended)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun metadataRevisionKeepsExistingGalleryIntentAdmission() = runBlocking {
        val operations = FakeOperations().apply { catalogMedia = listOf(unresolvedMedia(1)) }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "intent-metadata-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "intent-metadata-gallery", "all"))
        val intents = requireNotNull(runtime.galleryIntents.value)
        withTimeout(2_000) {
            while (runtime.galleryPresentation.value.catalog?.metadataRevision != 1L) delay(1)
        }

        assertTrue(intents.submitViewport(listOf(1L), revision = 1L))
        runtime.close()
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun queuedDownloadAdmissionWinsBeforeLaterGalleryIntentDispatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val downloadGate = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply { this.downloadGate = downloadGate }
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        suspend fun send(command: CameraRuntimeCommand, key: String) =
            async(start = CoroutineStart.UNDISPATCHED) { runtime.send(envelope(command, key, key)) }
                .also { advanceUntilIdle() }
                .await()

        send(CameraRuntimeCommand.Connect("camera-a"), "atomic-connect")
        send(CameraRuntimeCommand.LoadGallery("all"), "atomic-gallery")
        try {
            val gateway = requireNotNull(runtime.galleryIntents.value)
            val batchID = UUID.randomUUID()
            val download = async(start = CoroutineStart.UNDISPATCHED) {
                runtime.send(
                    envelope(
                        CameraRuntimeCommand.StartManualDownload(
                            batchID,
                            listOf(CameraRuntimeMediaKey.forMedia(operations.media)),
                            DownloadTransferMode.ORIGINAL,
                        ),
                        "atomic-download",
                        batchID.toString(),
                    ),
                )
            }
            val viewport = async(start = CoroutineStart.UNDISPATCHED) {
                gateway.submitViewport(listOf(operations.media.locator.objectHandle), revision = 1L)
            }

            advanceUntilIdle()

            assertTrue(download.await() is CameraRuntimeCommandResult.Completed)
            assertFalse(viewport.await())
            assertTrue(runtime.snapshot.value.execution is CameraExecutionState.Downloading)
            async { runtime.setAppForeground(true) }.also { advanceUntilIdle() }.await()
            assertEquals(CameraRecoveryState.None, runtime.snapshot.value.recovery)
            assertTrue(runtime.snapshot.value.execution is CameraExecutionState.Downloading)
            assertTrue(send(CameraRuntimeCommand.DiscardRecovery(batchID), "active-discard") is CameraRuntimeCommandResult.Failed)
            assertTrue(
                send(CameraRuntimeCommand.PauseDownload(batchID), "atomic-pause") is
                    CameraRuntimeCommandResult.Completed,
            )
            assertEquals(CameraDownloadState.Paused(batchID), runtime.snapshot.value.download)
            assertTrue(send(CameraRuntimeCommand.DiscardRecovery(batchID), "paused-discard") is CameraRuntimeCommandResult.Completed)
            assertNull(journal.findRecoverableBatch())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun newManualDownloadIsRejectedWithoutDeletingOlderFailedRecoverableBatch() = runBlocking {
        val operations = FakeOperations()
        val sink = FailFirstAcquireSink()
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = sink,
            telemetry = telemetry,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "replace-failed-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "replace-failed-gallery", "all"))
        val mediaKey = CameraRuntimeMediaKey.forMedia(operations.media)
        val firstBatchID = UUID.randomUUID()
        val secondBatchID = UUID.randomUUID()

        val first = runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    firstBatchID,
                    listOf(mediaKey),
                    DownloadTransferMode.ORIGINAL,
                ),
                "replace-failed-first",
                firstBatchID.toString(),
            ),
        )
        assertTrue(first is CameraRuntimeCommandResult.Completed)
        awaitDownloadState(runtime) { it is CameraDownloadState.Failed }

        val second = runtime.send(
            envelope(
                CameraRuntimeCommand.StartManualDownload(
                    secondBatchID,
                    listOf(mediaKey),
                    DownloadTransferMode.ORIGINAL,
                ),
                "replace-failed-second",
                secondBatchID.toString(),
            ),
        )

        assertTrue(second is CameraRuntimeCommandResult.Failed)
        assertEquals(firstBatchID, journal.findRecoverableBatch()?.batchID)
        assertNull(journal.downloadBatch(secondBatchID))
        assertTrue(runtime.snapshot.value.download is CameraDownloadState.Failed)
        val rejected = telemetry.events(DiagnosticRuntimeEvent.DOWNLOAD_SUBMISSION_REJECTED).single()
        assertEquals(secondBatchID.toString(), rejected.correlations.submissionID?.value)
        runtime.close()
    }

    @Test
    fun manualQuickAndRecoveryUseOnlyUnifiedDownloadSubmissionEntry() {
        val source = File("src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt").readText()

        assertFalse(source.contains("discardFailedRecoverableDownloadIfPresent"))
        assertFalse(source.contains("DownloadBatchRequest("))
        assertFalse(source.contains("downloadRuntime.execute("))
        assertFalse(source.contains("downloadRuntime.resume("))
        assertEquals(3, Regex("downloadRuntime\\.submit\\(").findAll(source).count())
        assertTrue(source.contains("DownloadTerminalOutcomeRouter.route"))
        DownloadTerminalOutcome.entries.forEach { outcome ->
            assertTrue("missing Runtime route for $outcome", source.contains("DownloadTerminalOutcome.${outcome.name}"))
        }
    }

    @Test
    fun wifiTransportLossRevokesGalleryClosesSessionAndPublishesRetryableTypedFailure() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )

        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "wifi-loss-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "wifi-loss-gallery", "all"))
        assertTrue(runtime.snapshot.value.galleryReady)
        val binding = CameraWifiTransportBinding(
            (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity,
            networkHandle = 55740L,
        )
        runtime.bindWifiTransport(binding)

        runtime.notifyTransportLost(binding)

        withTimeout(2_000) {
            while (runtime.snapshot.value.session !is CameraSessionState.Failed ||
                runtime.gallerySession.value != null || operations.closeCount != 1
            ) delay(1)
        }
        assertFalse(runtime.snapshot.value.galleryReady)
        assertNull(runtime.gallerySession.value)
        assertEquals(1, operations.closeCount)
        assertEquals(
            CameraConnectionFailureKind.TRANSPORT_LOST,
            runtime.snapshot.value.connection?.firstFailure?.kind,
        )

        val retry = runtime.send(
            envelope(CameraRuntimeCommand.Connect("camera-a"), "wifi-loss-retry", "camera-a"),
        )
        assertTrue(retry is CameraRuntimeCommandResult.Completed)
        assertTrue(runtime.snapshot.value.session is CameraSessionState.TransportReady)
        runtime.close()
    }

    @Test
    fun replacedWifiCallbackCannotAttributeOldSessionOrHandleLossToCurrentSession() = runBlocking {
        val operations = FakeOperations()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "wifi-fence-first-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("first"), "wifi-fence-first-gallery", "first"))
        val first = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        runtime.bindWifiTransport(CameraWifiTransportBinding(first, networkHandle = 111L))
        runtime.send(envelope(CameraRuntimeCommand.Disconnect("replace"), "wifi-fence-disconnect", "replace"))
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "wifi-fence-second-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("second"), "wifi-fence-second-gallery", "second"))
        val second = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        runtime.bindWifiTransport(CameraWifiTransportBinding(second, networkHandle = 222L))

        runtime.notifyTransportLost(CameraWifiTransportBinding(first, networkHandle = 111L))
        runtime.notifyTransportLost(CameraWifiTransportBinding(second, networkHandle = 111L))
        runtime.setAppForeground(true)

        assertEquals(CameraSessionState.TransportReady(second), runtime.snapshot.value.session)
        assertTrue(runtime.snapshot.value.galleryReady)
        assertEquals(1, operations.closeCount)

        runtime.notifyTransportLost(CameraWifiTransportBinding(second, networkHandle = 222L))
        runtime.setAppForeground(true)

        assertTrue(runtime.snapshot.value.session is CameraSessionState.Failed)
        assertFalse(runtime.snapshot.value.galleryReady)
        assertEquals(2, operations.closeCount)
        runtime.close()
    }

    @Test
    fun transportLossPublishesTypedFailureEvenWhenPhysicalCleanupFails() = runBlocking {
        val operations = FakeOperations().apply {
            closeFailure = IllegalStateException("PTP cleanup failed")
        }
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "cleanup-loss-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "cleanup-loss-gallery", "all"))
        val binding = CameraWifiTransportBinding(
            (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity,
            networkHandle = 55740L,
        )
        runtime.bindWifiTransport(binding)

        runtime.notifyTransportLost(binding)

        withTimeout(2_000) {
            while (runtime.snapshot.value.connection?.firstFailure?.kind != CameraConnectionFailureKind.TRANSPORT_LOST ||
                runtime.gallerySession.value != null || operations.closeCount != 1
            ) {
                delay(1)
            }
        }
        assertTrue(runtime.snapshot.value.session is CameraSessionState.Failed)
        assertFalse(runtime.snapshot.value.galleryReady)
        assertNull(runtime.gallerySession.value)
        assertEquals(1, operations.closeCount)
        runtime.close()
    }

    @Test
    fun concurrentPtpAndWifiFatalSignalsPublishOriginalTypedFailureAndCloseOnce() = runBlocking {
        val operations = FakeOperations().apply {
            closeFailure = IllegalStateException("secondary cleanup failure")
        }
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
            telemetry = telemetry,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "concurrent-loss-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "concurrent-loss-gallery", "all"))
        val identity = (runtime.snapshot.value.session as CameraSessionState.TransportReady).identity
        val commandID = UUID.randomUUID()
        val original = java.io.EOFException("original PTP EOF")
        val loss = CameraMediaTransportLoss(
            identity = identity,
            operation = com.camtransfer.media.CameraMediaCommandOperation.READ_PREVIEW,
            causeKind = com.camtransfer.media.CameraMediaTransportCauseKind.END_OF_STREAM,
            commandID = commandID,
            cause = original,
        )
        val wifiBinding = CameraWifiTransportBinding(identity, networkHandle = 55740L)
        runtime.bindWifiTransport(wifiBinding)

        kotlinx.coroutines.coroutineScope {
            val ptp = async(start = CoroutineStart.UNDISPATCHED) { runtime.notifyTransportLost(loss) }
            runtime.notifyTransportLost(wifiBinding)
            ptp.await()
        }

        withTimeout(2_000) {
            while (runtime.snapshot.value.session !is CameraSessionState.Failed || operations.closeCount != 1 ||
                runtime.gallerySession.value != null || original.suppressed.isEmpty()
            ) delay(1)
        }
        val failure = requireNotNull(runtime.snapshot.value.connection?.firstFailure)
        assertEquals(CameraConnectionFailureKind.TRANSPORT_LOST, failure.kind)
        assertEquals(identity.sessionID, failure.transport?.sessionID)
        assertEquals(identity.generation, failure.transport?.generation)
        assertEquals(commandID, failure.transport?.commandID)
        assertEquals("READ_PREVIEW", failure.transport?.operation)
        assertEquals("END_OF_STREAM", failure.transport?.causeKind)
        assertTrue(failure.detail.contains("original PTP EOF"))
        assertFalse(failure.detail.contains("secondary cleanup failure"))
        assertEquals(listOf("secondary cleanup failure"), original.suppressed.map { it.message })
        assertEquals(1, operations.closeCount)
        val transportLost = telemetry.events(DiagnosticRuntimeEvent.TRANSPORT_LOST).single()
        assertEquals(CameraTransportKind.WIFI_PTP.name, transportLost.evidence.transport?.value)
        assertEquals("READ_PREVIEW", transportLost.evidence.commandType?.value)
        assertEquals(commandID.toString(), transportLost.correlations.commandID?.value)
        assertEquals(identity.sessionID.toString(), transportLost.context.sessionID.value)
        assertEquals(identity.generation, transportLost.context.generation)
        assertEquals(DiagnosticExecutionState.FAILED, transportLost.context.executionState)
        runtime.close()
    }

    @Test
    fun fatalThumbnailPipelinePublishesTypedRuntimeFailureBeforePipelineCanLoseTheCause() = runBlocking {
        val original = java.io.EOFException("thumbnail pipeline EOF")
        val thumbnailStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations().apply {
            thumbnailFailure = original
            this.thumbnailStarted = thumbnailStarted
        }
        val runtime = DefaultCameraSessionRuntime(
            journal = journal,
            mutation = SessionMutationCoordinator(CameraSessionFactory { context ->
                preparedOrchestrator(context, operations)
            }),
            sink = NoOpSink,
        )
        runtime.send(envelope(CameraRuntimeCommand.Connect("camera-a"), "pipeline-loss-connect", "camera-a"))
        runtime.send(envelope(CameraRuntimeCommand.LoadGallery("all"), "pipeline-loss-gallery", "all"))

        assertTrue(requestThumbnail(runtime, awaitLoaded = false))
        withTimeout(2_000) { thumbnailStarted.await() }

        withTimeout(2_000) {
            while (runtime.snapshot.value.session !is CameraSessionState.Failed ||
                runtime.gallerySession.value != null
            ) delay(1)
        }
        val failure = requireNotNull(runtime.snapshot.value.connection?.firstFailure)
        assertEquals(CameraConnectionFailureKind.TRANSPORT_LOST, failure.kind)
        assertEquals("READ_THUMBNAIL", failure.transport?.operation)
        assertEquals("END_OF_STREAM", failure.transport?.causeKind)
        assertTrue(failure.transport?.commandID != null)
        assertTrue(failure.detail.contains("thumbnail pipeline EOF"))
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
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val reconstructed = DefaultCameraSessionRuntime(
            journal,
            SessionMutationCoordinator(factory),
            sink = NoOpSink,
            telemetry = telemetry,
        )
        awaitRecoveryState(reconstructed) { it is CameraRecoveryState.OfferAvailable }
        reconstructed.setAppForeground(true)
        awaitRecoveryState(reconstructed) { it is CameraRecoveryState.CameraTransferRequired }

        reconstructed.send(
            envelope(CameraRuntimeCommand.ConfirmRecovery(batchID), "confirm-recovery", batchID.toString()),
        )
        awaitDownloadState(reconstructed) { it is CameraDownloadState.Completed }
        awaitRecoveryState(reconstructed) { it == CameraRecoveryState.None }

        val newSessionID = (reconstructed.snapshot.value.session as CameraSessionState.TransportReady).identity.sessionID
        assertFalse(firstSessionID == newSessionID)
        assertEquals(CameraRecoveryState.None, reconstructed.snapshot.value.recovery)
        assertNull(journal.findRecoverableBatch())
        assertTrue(telemetry.events(DiagnosticRuntimeEvent.RECOVERY_STARTED).isNotEmpty())
        val recovered = telemetry.events(DiagnosticRuntimeEvent.RECOVERY_COMPLETED).single()
        assertEquals(newSessionID.toString(), recovered.context.sessionID.value)
        assertEquals(DiagnosticExecutionState.SESSION_PREPARED, recovered.context.executionState)
        assertEquals(batchID.toString(), recovered.correlations.batchID?.value)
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

    private suspend fun requestThumbnail(
        runtime: DefaultCameraSessionRuntime,
        revision: Long = 1L,
        awaitLoaded: Boolean = true,
    ): Boolean {
        val accepted = requireNotNull(runtime.galleryIntents.value).submitViewport(listOf(1L), revision)
        if (accepted && awaitLoaded) {
            withTimeout(2_000) {
                while (1L !in runtime.galleryPresentation.value.thumbnails.loadedHandles) delay(1)
            }
        }
        return accepted
    }

    private class FakeOperations : CameraTransportOperations {
        private var concurrentCalls = 0
        var maxConcurrentCalls = 0
        var closeCount = 0
        var closeFailure: Throwable? = null
        var thumbnailGate: CompletableDeferred<Unit>? = null
        var thumbnailStarted: CompletableDeferred<Unit>? = null
        var thumbnailFailure: Throwable? = null
        val thumbnailReadHandles = mutableListOf<Long>()
        var previewStarted: CompletableDeferred<Unit>? = null
        val previewReadHandles = mutableListOf<Long>()
        var originalWrites = 0
        var compressedWrites = 0
        var queryCount = 0
        var downloadGate: CompletableDeferred<Unit>? = null
        var catalogFailure: Throwable? = null
        val catalogFailuresAt = mutableSetOf<Int>()
        val catalogGates = mutableMapOf<Int, CompletableDeferred<Unit>>()
        var catalogMedia: List<CameraMediaReference>? = null
        var objectInfoGate: CompletableDeferred<Unit>? = null
        var objectInfoGatedHandles: Set<Long>? = null
        var objectInfoStarted: CompletableDeferred<Unit>? = null
        var objectInfoReads = 0
        var objectInfoResolved = 0
        var objectInfoCancelled = 0
        lateinit var session: CameraSessionIdentity
        lateinit var media: CameraMediaReference

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot {
            queryCount += 1
            catalogGates[queryCount]?.await()
            catalogFailure?.let { throw it }
            if (queryCount in catalogFailuresAt) error("catalog unavailable at query $queryCount")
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
            val scriptedMedia = catalogMedia?.map { scripted ->
                scripted.copy(
                    identity = scripted.identity.copy(cameraID = session.cameraID),
                    locator = scripted.locator.copy(sessionID = session.sessionID),
                )
            }
            return call { CameraCatalogSnapshot(query.identity, scriptedMedia ?: listOf(media)) }
        }

        override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray =
            call {
                thumbnailReadHandles += media.locator.objectHandle
                thumbnailStarted?.complete(Unit)
                try {
                    thumbnailGate?.await()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    thumbnailGate = null
                    throw cancelled
                }
                thumbnailFailure?.let { throw it }
                jpeg(7)
            }

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = call {
            originalWrites += 1
            downloadGate?.await()
            sink.withOutputStream { it.write(byteArrayOf(1, 2, 3)); 3L }
        }

        override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = call {
            objectInfoReads += 1
            objectInfoStarted?.complete(Unit)
            try {
                if (objectInfoGatedHandles?.contains(media.locator.objectHandle) != false) objectInfoGate?.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                objectInfoCancelled += 1
                objectInfoGate = null
                throw cancelled
            }
            objectInfoResolved += 1
            CameraObjectDetails("resolved-${media.locator.objectHandle}.JPG", 10, format = 0x3801)
        }
        override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = call {
            previewReadHandles += media.locator.objectHandle
            previewStarted?.complete(Unit)
            jpeg(7)
        }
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
            closeFailure?.let { throw it }
            return PhysicalCleanupOutcome.CLOSED
        }

        private suspend fun <T> call(block: suspend () -> T): T {
            concurrentCalls += 1
            maxConcurrentCalls = maxOf(maxConcurrentCalls, concurrentCalls)
            return try { block() } finally { concurrentCalls -= 1 }
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runUntil(condition: () -> Boolean) {
            repeat(10_000) {
                if (condition()) return
                check(runNext()) { "manual dispatcher became idle before condition was satisfied" }
            }
            error("manual dispatcher exceeded task limit")
        }

        fun runUntilIdle() {
            while (runNext()) Unit
        }

        private fun runNext(): Boolean {
            val task = tasks.pollFirst() ?: return false
            task.run()
            return true
        }
    }

    private fun unresolvedMedia(handle: Long): CameraMediaReference = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = "camera-a",
            storageIdentity = "storage-a",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3000,
            size = 0,
            captureDate = "20260813",
            filename = "0x%08X".format(handle),
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(UUID(0, 0), 0, handle),
        metadataResolved = false,
    )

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

    private class BlockingLocalCommitSink(
        private val copyStarted: CompletableDeferred<Unit>,
        private val copyCancelled: CompletableDeferred<Unit>? = null,
    ) : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE
        private var copyCalls = 0

        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation =
            error("local recovery must resume persisted staging")

        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ) = DownloadReconciliation.ResumeLocal(requireNotNull(stagingDescriptor), finalUri)

        override suspend fun resumeLocal(
            intent: DownloadSinkIntent,
            stagingDescriptor: String,
            providerUri: String?,
        ): DownloadAllocation = object : DownloadAllocation {
            override val stagingDescriptor = stagingDescriptor
            override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T =
                error("camera transfer must not run")
            override suspend fun prepareProvider() = "content://media/${intent.itemID}"
            override suspend fun copyToProvider() {
                copyCalls += 1
                if (copyCalls == 1) {
                    copyStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        copyCancelled?.complete(Unit)
                    }
                }
            }
            override suspend fun publishAndReadback(expectedBytes: Long) =
                DownloadCommitResult("content://media/${intent.itemID}", expectedBytes, null)
            override suspend fun cleanupVerified() = Unit
            override suspend fun commit(expectedBytes: Long): DownloadCommitResult =
                error("split commit is required")
            override suspend fun abort() = Unit
        }
    }

    private suspend fun persistRecoverableLocalCommit(batchID: UUID, itemID: UUID) {
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID,
                "camera-a",
                DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    itemID,
                    batchID,
                    0,
                    "stable-media",
                    "stable-media",
                    "STORAGE_PATH_EXACT",
                    state = DownloadItemJournalState.COMMITTING,
                    stateVersion = 0,
                    bytesTransferred = 3,
                    expectedBytes = 3,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        journal.persistDownloadCommit(
            DownloadCommitJournalRecord(
                itemID,
                "batch-0",
                DownloadSinkType.MEDIA_STORE.name,
                "Pictures/CamTransfer/DSCF0001.JPG",
                "/staging/DSCF0001.JPG",
                null,
                null,
                DownloadCommitJournalPhase.INTENT_PERSISTED,
                0,
                3,
                null,
            ),
        )
        assertTrue(journal.compareAndSetDownloadCommitPhase(itemID, 0, DownloadCommitJournalPhase.STAGING_ALLOCATED, "/staging/DSCF0001.JPG", null, null, 3, null))
        assertTrue(journal.compareAndSetDownloadCommitPhase(itemID, 1, DownloadCommitJournalPhase.TRANSFER_VERIFIED, "/staging/DSCF0001.JPG", null, null, 3, null))
    }

    private class FailFirstAcquireSink : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE
        private var shouldFail = true

        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
            if (shouldFail) {
                shouldFail = false
                throw IOException("first allocation failed")
            }
            return object : DownloadAllocation {
                override val stagingDescriptor = "content://pending/${intent.itemID}"
                override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T =
                    block(OutputStream.nullOutputStream())
                override suspend fun commit(expectedBytes: Long) =
                    DownloadCommitResult("content://final/${intent.itemID}", expectedBytes, null)
                override suspend fun abort() = Unit
            }
        }

        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ) = DownloadReconciliation.Allocate
    }

    private companion object {
        fun jpeg(value: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(value, 0, 0))
            }
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
                output.toByteArray()
            }
        }
    }
}
