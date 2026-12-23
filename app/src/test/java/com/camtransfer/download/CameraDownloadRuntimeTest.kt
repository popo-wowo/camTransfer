package com.camtransfer.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.DownloadMediaGateway
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadCommitJournalRecord
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.DownloadBatchJournalState
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.persistence.RuntimeRecoveryJournalRecord
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionFence
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.io.OutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraDownloadRuntimeTest {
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
    fun publishesFirstSavedItemWhileSecondTransferIsStillBlocked() = runBlocking {
        val identity = sessionIdentity()
        val events = mutableListOf<String>()
        val secondStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val runtime = CameraDownloadRuntime(journal)
        val delegate = RecordingDownloadGateway(identity, events)
        val gateway = object : DownloadMediaGateway by delegate {
            override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long {
                if (media.locator.objectHandle == 2L) {
                    secondStarted.complete(Unit)
                    gate.await()
                }
                return delegate.writeOriginal(media, sink)
            }
        }
        val batchID = UUID.randomUUID()
        val download = async {
            runtime.execute(gateway, DownloadBatchRequest(
                origin = DownloadBatchOrigin.GALLERY_MANUAL,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                entitlementLeaseID = "test",
                items = listOf(1L, 2L).map { DownloadItemRequest(media(identity, it), DownloadTransferMode.ORIGINAL) },
                batchID = batchID,
            ), RecordingDownloadSink(events))
        }
        try {
            withTimeout(2_000) { secondStarted.await() }
            val progress = requireNotNull(runtime.progress.value)
            assertEquals(batchID, progress.batchID)
            assertEquals(identity, progress.session)
            assertEquals(listOf(DownloadItemJournalState.COMPLETED, DownloadItemJournalState.TRANSFERRING), progress.items.map { it.record.state })
            assertTrue(requireNotNull(progress.items.first().finalUri).startsWith("content://final/"))
            assertEquals(3L, progress.items.first().record.bytesTransferred)
            assertEquals(2L, progress.items[1].media?.locator?.objectHandle)
            assertFalse(download.isCompleted)
        } finally {
            gate.complete(Unit)
            download.await()
        }
    }

    @Test
    fun actualSubmissionPathEmitsAcceptedAndTransferVerifiedWithSessionCorrelations() = runBlocking {
        val identity = sessionIdentity()
        val selected = media(identity, 1)
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val submission = CameraDownloadSubmission(
            submissionID = UUID.randomUUID(),
            rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
            attemptKind = DownloadAttemptKind.NORMAL,
            requests = listOf(CameraDownloadRequest(selected.locator, selected.identity, DownloadTransferMode.ORIGINAL)),
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
            target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(identity)),
        )

        CameraDownloadRuntime(journal, clock = { 100L }, telemetry = telemetry).submit(
            gateway = RecordingDownloadGateway(identity, mutableListOf()),
            submission = submission,
            hydratedMedia = listOf(selected),
            sink = RecordingDownloadSink(mutableListOf()),
        )

        val accepted = telemetry.events(CameraRuntimeEvent.DOWNLOAD_SUBMISSION_ACCEPTED).single()
        assertEquals(identity.sessionID.toString(), accepted.context.sessionID.value)
        assertEquals(identity.generation, accepted.context.generation)
        assertEquals(CameraRuntimeExecutionState.DOWNLOAD_ADMITTING, accepted.context.executionState)
        assertEquals(submission.submissionID.toString(), accepted.correlations.submissionID?.value)
        assertEquals(CameraRuntimeOutcome.ACCEPTED, accepted.evidence.outcome)
        val verified = telemetry.events(CameraRuntimeEvent.DOWNLOAD_TRANSFER_VERIFIED).single()
        assertEquals(CameraRuntimeExecutionState.DOWNLOADING, verified.context.executionState)
        assertEquals(1L, verified.evidence.handle)
        assertEquals(3L, verified.evidence.bytes)
        assertEquals(submission.submissionID.toString(), verified.correlations.batchID?.value)
        assertEquals(submission.submissionID.toString(), verified.correlations.submissionID?.value)
        val saved = telemetry.events(CameraRuntimeEvent.DOWNLOAD_ITEM_COMPLETED).single()
        assertEquals(verified.correlations, saved.correlations)
        assertEquals(verified.evidence.bytes, saved.evidence.bytes)
        assertEquals(DownloadItemJournalState.COMPLETED,
            journal.downloadItem(UUID.fromString(saved.correlations.transferID!!.value))?.state)
    }

    @Test
    fun rejectedSubmissionEmitsBoundedEvidenceWithoutChangingRecoverableBatch() = runBlocking {
        val identity = sessionIdentity()
        val selected = media(identity, 1)
        val recoverableBatchID = UUID.randomUUID()
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID = recoverableBatchID,
                cameraID = identity.cameraID,
                rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL.name,
                attemptKind = DownloadAttemptKind.NORMAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "old-lease",
                state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                com.camtransfer.persistence.DownloadItemJournalRecord(
                    itemID = UUID.randomUUID(),
                    batchID = recoverableBatchID,
                    ordinal = 0,
                    batchMediaKey = requireNotNull(DownloadRecoveryPolicy.stableMediaKey(selected.identity)),
                    stableMediaKey = DownloadRecoveryPolicy.stableMediaKey(selected.identity),
                    identityStrength = selected.identity.strength.name,
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = selected.identity.size,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val submission = CameraDownloadSubmission(
            submissionID = UUID.randomUUID(),
            rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
            attemptKind = DownloadAttemptKind.NORMAL,
            requests = listOf(CameraDownloadRequest(selected.locator, selected.identity, DownloadTransferMode.ORIGINAL)),
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
            target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(identity)),
        )

        val error = runCatching {
            CameraDownloadRuntime(journal, telemetry = telemetry).submit(
                RecordingDownloadGateway(identity, mutableListOf()),
                submission,
                listOf(selected),
                RecordingDownloadSink(mutableListOf()),
            )
        }.exceptionOrNull()

        assertTrue(error is DownloadSubmissionAdmissionException)
        val rejected = telemetry.events(CameraRuntimeEvent.DOWNLOAD_SUBMISSION_REJECTED).single()
        assertEquals(CameraRuntimeOutcome.REJECTED, rejected.evidence.outcome)
        assertEquals(submission.submissionID.toString(), rejected.correlations.submissionID?.value)
        assertEquals(recoverableBatchID, journal.findRecoverableBatch()?.batchID)
    }

    @Test
    fun localProviderCopyRemainsCancellableBeforeTheAtomicPublishReadbackWindow() {
        val source = File("src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt").readText()
        val localCommit = source.substringAfter("private suspend fun completeLocalCommit(")
            .substringBefore("private suspend fun finishStoppedBatch")

        assertTrue(localCommit.indexOf("allocation.copyToProvider()") < localCommit.indexOf("withContext(NonCancellable)"))
        assertTrue(localCommit.substringAfter("withContext(NonCancellable)").contains("allocation.publishAndReadback"))
    }

    @Test
    fun persistsBatchBeforeQueueAndCommitsItemsSequentially() = runBlocking {
        val identity = sessionIdentity()
        val events = mutableListOf<String>()
        val gateway = RecordingDownloadGateway(identity, events)
        val sink = RecordingDownloadSink(events)
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })
        val media = listOf(media(identity, 1), media(identity, 2))

        val batchID = runtime.execute(
            gateway = gateway,
            request = DownloadBatchRequest(
                origin = DownloadBatchOrigin.GALLERY_MANUAL,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                entitlementLeaseID = "lease-a",
                items = media.map { DownloadItemRequest(it, DownloadTransferMode.ORIGINAL) },
            ),
            sink = sink,
        )

        assertEquals(
            listOf(
                "allocate:0", "write:1", "commit:0",
                "allocate:1", "write:2", "commit:1",
            ),
            events,
        )
        assertEquals(listOf(0, 1), journal.downloadItems(batchID).map { it.ordinal })
        val completedItems = journal.downloadItems(batchID)
        assertTrue(completedItems.all { it.state == DownloadItemJournalState.COMPLETED })
        val commitPhases = completedItems.map { journal.downloadCommit(it.itemID)?.commitStage }
        assertTrue(commitPhases.all { it == DownloadCommitJournalPhase.COMPLETED })
        assertNull(journal.findRecoverableBatch())
        assertEquals(DownloadRuntimeState.Completed(batchID), runtime.state.value)
    }

    @Test
    fun productionRuntimeBuildsRafAndUnknownBinarySinkIntentsFromRealMedia() = runBlocking {
        val identity = sessionIdentity()
        val intents = mutableListOf<DownloadSinkIntent>()
        val sink = RecordingDownloadSink(mutableListOf(), intents)

        CameraDownloadRuntime(journal, clock = { 100L }).execute(
            gateway = RecordingDownloadGateway(identity, mutableListOf()),
            request = DownloadBatchRequest(
                origin = DownloadBatchOrigin.GALLERY_MANUAL,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                entitlementLeaseID = "mime-intent",
                items = listOf(
                    DownloadItemRequest(media(identity, 1, filename = "DSCF0001.RAF"), DownloadTransferMode.ORIGINAL),
                    DownloadItemRequest(media(identity, 2, filename = "CAMERA_PAYLOAD.BIN"), DownloadTransferMode.ORIGINAL),
                ),
            ),
            sink = sink,
        )

        assertEquals("image/x-fuji-raf", intents[0].mimeType)
        assertEquals("Pictures/CamTransfer", intents[0].relativePath)
        assertEquals("application/octet-stream", intents[1].mimeType)
        assertEquals("Download/CamTransfer", intents[1].relativePath)
    }

    @Test
    fun terminalSecurityFailureIsNotRecoverableAndRoutesWithoutRecoveryRetention() = runBlocking {
        val identity = sessionIdentity()
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })

        val error = runCatching {
            runtime.execute(
                gateway = RecordingDownloadGateway(identity, mutableListOf()),
                request = DownloadBatchRequest(
                    origin = DownloadBatchOrigin.GALLERY_MANUAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                    entitlementLeaseID = "terminal-security",
                    items = listOf(DownloadItemRequest(media(identity, 1), DownloadTransferMode.ORIGINAL)),
                ),
                sink = FailingDownloadSink(SecurityException("provider denied")),
            )
        }.exceptionOrNull()

        val state = runtime.state.value as DownloadRuntimeState.Failed
        val batch = requireNotNull(journal.downloadBatch(state.batchID))
        assertTrue(error is SecurityException)
        assertFalse(state.recoverable)
        assertEquals(DownloadBatchJournalState.FAILED_TERMINAL, batch.state)
        assertTrue(journal.downloadItems(batch.batchID).all { it.state == DownloadItemJournalState.FAILED_TERMINAL })
        assertNull(journal.findRecoverableBatch())
        assertEquals(
            DownloadTerminalRoute.ReturnToGallery,
            DownloadTerminalOutcomeRouter.route(
                DownloadBatchOrigin.GALLERY_MANUAL,
                DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                DownloadTerminalOutcome.FAILED_TERMINAL,
                transportHealthy = true,
            ),
        )
    }

    @Test
    fun failureClassifierOnlyKeepsTransientIoAndRecoverableCommitStagesRecoverable() {
        assertEquals(
            CameraDownloadFailureDisposition.TERMINAL,
            CameraDownloadFailureClassifier.classify(SecurityException("denied"), null),
        )
        assertEquals(
            CameraDownloadFailureDisposition.TERMINAL,
            CameraDownloadFailureClassifier.classify(
                DownloadStableIdentityMismatchException("stable identity changed"),
                DownloadCommitJournalPhase.INTENT_PERSISTED,
            ),
        )
        assertEquals(
            CameraDownloadFailureDisposition.TERMINAL,
            CameraDownloadFailureClassifier.classify(
                DownloadCommitException(
                    DownloadCommitJournalPhase.READBACK_VERIFIED,
                    "content://media/1",
                    1,
                    3,
                    2,
                    "content validation failed",
                ),
                DownloadCommitJournalPhase.COMMIT_PUBLISHED,
            ),
        )
        assertEquals(
            CameraDownloadFailureDisposition.RECOVERABLE,
            CameraDownloadFailureClassifier.classify(IOException("transport reset"), null),
        )
        assertEquals(
            CameraDownloadFailureDisposition.RECOVERABLE,
            CameraDownloadFailureClassifier.classify(
                IllegalStateException("process stopped after provider allocation"),
                DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
            ),
        )
    }

    @Test
    fun lowConfidenceMediaIsNeverEligibleForAutomaticCrossSessionRecovery() {
        val identity = sessionIdentity()
        val weak = media(identity, 1, CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE)
        val strong = media(identity, 2, CameraMediaIdentityStrength.STORAGE_PATH_EXACT)

        assertNull(DownloadRecoveryPolicy.stableMediaKey(weak.identity))
        assertFalse(DownloadRecoveryPolicy.canAutomaticallyResume(weak.identity))
        assertTrue(DownloadRecoveryPolicy.canAutomaticallyResume(strong.identity))
    }

    @Test
    fun persistsTransferModeForProcessDeathRecovery() = runBlocking {
        val identity = sessionIdentity()
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })

        val batchID = runtime.execute(
            gateway = RecordingDownloadGateway(identity, mutableListOf()),
            request = DownloadBatchRequest(
                origin = DownloadBatchOrigin.GALLERY_MANUAL,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                entitlementLeaseID = "lease-compressed",
                items = listOf(DownloadItemRequest(media(identity, 1), DownloadTransferMode.COMPRESSED)),
            ),
            sink = RecordingDownloadSink(mutableListOf()),
        )

        assertEquals("COMPRESSED", journal.downloadItems(batchID).single().transferMode)
    }

    @Test
    fun unifiedSubmissionPersistsRootOriginAndAttemptKind() = runBlocking {
        val identity = sessionIdentity()
        val selected = media(identity, 1)
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })
        val submission = CameraDownloadSubmission(
            submissionID = UUID.randomUUID(),
            rootOrigin = DownloadBatchOrigin.QUICK_DOWNLOAD,
            attemptKind = DownloadAttemptKind.NORMAL,
            requests = listOf(CameraDownloadRequest(selected.locator, selected.identity, DownloadTransferMode.ORIGINAL)),
            completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
            target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(identity)),
            entitlementLeaseID = "quick-lease",
        )

        val batchID = runtime.submit(
            gateway = RecordingDownloadGateway(identity, mutableListOf()),
            submission = submission,
            hydratedMedia = listOf(selected),
            sink = RecordingDownloadSink(mutableListOf()),
        )

        val persisted = requireNotNull(journal.downloadBatch(batchID))
        assertEquals(DownloadBatchOrigin.QUICK_DOWNLOAD.name, persisted.rootOrigin)
        assertEquals(DownloadAttemptKind.NORMAL.name, persisted.attemptKind)
        assertEquals("quick-lease", persisted.entitlementLeaseID)
    }

    @Test
    fun normalSubmissionPreflightDoesNotDeleteRecoverableEvidence() = runBlocking {
        val identity = sessionIdentity()
        val selected = media(identity, 1)
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })
        val firstBatchID = UUID.randomUUID()
        journal.createDownloadBatch(
            com.camtransfer.persistence.DownloadBatchJournalRecord(
                batchID = firstBatchID,
                cameraID = identity.cameraID,
                rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL.name,
                attemptKind = DownloadAttemptKind.NORMAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "old-lease",
                state = com.camtransfer.persistence.DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                com.camtransfer.persistence.DownloadItemJournalRecord(
                    itemID = UUID.randomUUID(),
                    batchID = firstBatchID,
                    ordinal = 0,
                    batchMediaKey = requireNotNull(DownloadRecoveryPolicy.stableMediaKey(selected.identity)),
                    stableMediaKey = DownloadRecoveryPolicy.stableMediaKey(selected.identity),
                    identityStrength = selected.identity.strength.name,
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = selected.identity.size,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        val submission = CameraDownloadSubmission(
            submissionID = UUID.randomUUID(),
            rootOrigin = DownloadBatchOrigin.QUICK_DOWNLOAD,
            attemptKind = DownloadAttemptKind.NORMAL,
            requests = listOf(CameraDownloadRequest(selected.locator, selected.identity, DownloadTransferMode.ORIGINAL)),
            completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
            target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(identity)),
        )

        val admission = runtime.preflight(submission)

        assertEquals(DownloadSubmissionAdmission.RecoverableBatchExists(firstBatchID), admission)
        assertEquals(firstBatchID, journal.findRecoverableBatch()?.batchID)
    }

    @Test
    fun recoveryRequiresPersistedBatchTarget() {
        val identity = sessionIdentity()
        val selected = media(identity, 1)

        val result = runCatching {
            CameraDownloadSubmission(
                submissionID = UUID.randomUUID(),
                rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
                attemptKind = DownloadAttemptKind.RECOVERY,
                requests = listOf(CameraDownloadRequest(selected.locator, selected.identity, DownloadTransferMode.ORIGINAL)),
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                target = CameraDownloadTarget.CameraSessionTarget(CameraSessionFence.from(identity)),
            )
        }

        assertTrue(result.isFailure)
    }

    @Test
    fun recoveryRejectsFallbackWhoseHydratedStableIdentityDoesNotMatch() = runBlocking {
        val originalIdentity = sessionIdentity()
        val recoveredIdentity = sessionIdentity().copy(cameraID = originalIdentity.cameraID)
        val original = media(originalIdentity, 1)
        val wrongHydrated = media(recoveredIdentity, 2).copy(
            identity = media(recoveredIdentity, 2).identity.copy(
                filename = original.identity.filename,
                size = original.identity.size + 1,
            ),
        )
        val batchID = UUID.randomUUID()
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })
        val stableKey = requireNotNull(DownloadRecoveryPolicy.stableMediaKey(original.identity))
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID, originalIdentity.cameraID, DownloadBatchOrigin.GALLERY_MANUAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "lease", state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0, createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            ),
            listOf(DownloadItemJournalRecord(
                UUID.randomUUID(), batchID, 0, stableKey, stableKey, original.identity.strength.name,
                state = DownloadItemJournalState.FAILED_RECOVERABLE, stateVersion = 0,
                bytesTransferred = 0, expectedBytes = original.identity.size, updatedAtEpochMillis = 1,
            )),
        )

        val result = runCatching {
            runtime.resume(
                gateway = RecordingDownloadGateway(recoveredIdentity, mutableListOf()),
                batch = requireNotNull(journal.downloadBatch(batchID)),
                mediaByStableKey = mapOf(
                    requireNotNull(DownloadRecoveryPolicy.stableMediaKey(original.identity)) to wrongHydrated,
                ),
                sink = RecordingDownloadSink(mutableListOf()),
            )
        }

        assertTrue(result.isFailure)
        assertEquals(DownloadBatchJournalState.FAILED_TERMINAL, journal.downloadBatch(batchID)?.state)
        assertNull(journal.findRecoverableBatch())
    }

    @Test
    fun recoverySubmissionPersistsRecoveryAttemptOnExistingBatch() = runBlocking {
        val oldIdentity = sessionIdentity()
        val newIdentity = sessionIdentity().copy(cameraID = oldIdentity.cameraID)
        val oldMedia = media(oldIdentity, 1)
        val hydrated = oldMedia.copy(locator = oldMedia.locator.copy(sessionID = newIdentity.sessionID))
        val stableKey = requireNotNull(DownloadRecoveryPolicy.stableMediaKey(oldMedia.identity))
        val batchID = UUID.randomUUID()
        journal.createDownloadBatch(
            com.camtransfer.persistence.DownloadBatchJournalRecord(
                batchID = batchID,
                cameraID = oldIdentity.cameraID,
                rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL.name,
                attemptKind = DownloadAttemptKind.NORMAL.name,
                completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY.name,
                entitlementLeaseID = "recovery-lease",
                state = com.camtransfer.persistence.DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0,
                createdAtEpochMillis = 1,
                updatedAtEpochMillis = 1,
            ),
            listOf(
                DownloadItemJournalRecord(
                    UUID.randomUUID(), batchID, 0, "previously-saved", null, "SESSION_ONLY",
                    state = DownloadItemJournalState.COMPLETED, stateVersion = 0,
                    bytesTransferred = 3, expectedBytes = 3, updatedAtEpochMillis = 1,
                ),
                com.camtransfer.persistence.DownloadItemJournalRecord(
                    itemID = UUID.randomUUID(),
                    batchID = batchID,
                    ordinal = 1,
                    batchMediaKey = stableKey,
                    stableMediaKey = stableKey,
                    identityStrength = oldMedia.identity.strength.name,
                    state = DownloadItemJournalState.FAILED_RECOVERABLE,
                    stateVersion = 0,
                    bytesTransferred = 0,
                    expectedBytes = oldMedia.identity.size,
                    updatedAtEpochMillis = 1,
                ),
            ),
        )
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })
        val submission = CameraDownloadSubmission(
            submissionID = UUID.randomUUID(),
            rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
            attemptKind = DownloadAttemptKind.RECOVERY,
            requests = listOf(CameraDownloadRequest(oldMedia.locator, oldMedia.identity, DownloadTransferMode.ORIGINAL)),
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
            target = CameraDownloadTarget.CameraSessionTarget(
                fence = CameraSessionFence.from(newIdentity),
                persistedBatchID = batchID,
            ),
            entitlementLeaseID = "recovery-lease",
        )

        runtime.submit(
            gateway = RecordingDownloadGateway(newIdentity, mutableListOf()),
            submission = submission,
            hydratedMedia = listOf(hydrated),
            sink = RecordingDownloadSink(mutableListOf()),
        )

        assertEquals(DownloadAttemptKind.RECOVERY.name, journal.downloadBatch(batchID)?.attemptKind)
        assertEquals(listOf(DownloadItemJournalState.COMPLETED, DownloadItemJournalState.COMPLETED),
            journal.downloadItems(batchID).map { it.state })
        assertNull(journal.downloadCommit(journal.downloadItems(batchID).first().itemID))
    }

    @Test
    fun terminalOutcomeRouterCoversPolicyOverridesAndRecoveryRetention() {
        val recoveryOutcomes = setOf(
            DownloadTerminalOutcome.PAUSED,
            DownloadTerminalOutcome.FAILED_RECOVERABLE,
            DownloadTerminalOutcome.SYSTEM_STOPPED,
        )
        DownloadTerminalOutcome.entries.forEach { outcome ->
            val keepExpected = if (outcome in recoveryOutcomes) {
                DownloadTerminalRoute.PreserveRecovery
            } else {
                DownloadTerminalRoute.ReturnToGallery
            }
            val disconnectExpected = when {
                outcome in recoveryOutcomes -> DownloadTerminalRoute.PreserveRecovery
                outcome == DownloadTerminalOutcome.USER_CANCELLED -> DownloadTerminalRoute.ReturnToGallery
                else -> DownloadTerminalRoute.DisconnectToHome
            }
            assertEquals(
                "keep outcome=$outcome",
                keepExpected,
                DownloadTerminalOutcomeRouter.route(
                    DownloadBatchOrigin.GALLERY_MANUAL,
                    DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                    outcome,
                    transportHealthy = true,
                ),
            )
            assertEquals(
                "disconnect outcome=$outcome",
                disconnectExpected,
                DownloadTerminalOutcomeRouter.route(
                    DownloadBatchOrigin.QUICK_DOWNLOAD,
                    DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
                    outcome,
                    transportHealthy = true,
                ),
            )
        }
        assertEquals(
            DownloadTerminalRoute.DisconnectToHome,
            DownloadTerminalOutcomeRouter.route(
                DownloadBatchOrigin.QUICK_DOWNLOAD,
                DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                DownloadTerminalOutcome.USER_CANCELLED,
                transportHealthy = false,
            ),
        )
    }

    @Test
    fun discardRequiresTheCurrentBatchAndOnlyCleansItsOwnUnpublishedAllocations() = runBlocking {
        val batchID = UUID.randomUUID()
        val other = UUID.randomUUID()
        val records = (0..4).map { ordinal ->
            DownloadItemJournalRecord(
                UUID.randomUUID(), batchID, ordinal, "media-$ordinal", null, "SESSION_ONLY",
                state = if (ordinal == 1) DownloadItemJournalState.COMPLETED else DownloadItemJournalState.FAILED_RECOVERABLE,
                stateVersion = 0, bytesTransferred = 3, expectedBytes = 3, updatedAtEpochMillis = 1,
            )
        }
        journal.createDownloadBatch(
            DownloadBatchJournalRecord(
                batchID, "camera", "GALLERY_MANUAL", completionPolicy = "KEEP_SESSION_AND_RETURN_GALLERY",
                entitlementLeaseID = "lease", state = DownloadBatchJournalState.FAILED_RECOVERABLE,
                stateVersion = 0, createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            ),
            records,
        )
        records.forEach { record ->
            val index = record.ordinal
            journal.persistDownloadCommit(DownloadCommitJournalRecord(
                itemID = record.itemID,
                externalAllocationKey = if (index == 2) "$other:2" else "$batchID:$index",
                sinkType = DownloadSinkType.MEDIA_STORE.name,
                targetDescriptor = "Pictures/CamTransfer/$index.JPG",
                appStagingPath = "/staging/$index",
                providerUri = "content://media/$index",
                finalUri = if (index == 4) "content://media/4" else null,
                commitStage = DownloadCommitJournalPhase.INTENT_PERSISTED,
                phaseVersion = 0, verifiedSize = 3, verifiedHash = null,
            ))
            val end = if (index == 3) DownloadCommitJournalPhase.COMMIT_PUBLISHED
                else DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED
            for (phase in DownloadCommitJournalPhase.entries.drop(1).take(end.ordinal)) {
                assertTrue(journal.compareAndSetDownloadCommitPhase(
                    record.itemID, phase.ordinal - 1L, phase, "/staging/$index",
                    "content://media/$index", if (index == 4) "content://media/4" else null, 3, null,
                ))
            }
        }
        val cleaned = mutableListOf<Int>()
        val sink = object : DownloadSink by RecordingDownloadSink(mutableListOf()) {
            override suspend fun discard(intent: DownloadSinkIntent, stagingDescriptor: String?, providerUri: String?) {
                assertNull(journal.downloadBatch(batchID))
                cleaned += intent.ordinal
                throw SecurityException("provider permission revoked")
            }
        }
        val runtime = CameraDownloadRuntime(journal)
        assertFalse(runtime.discard(other, sink))
        assertTrue(cleaned.isEmpty())
        assertTrue(runtime.discard(batchID, sink))
        assertNull(journal.findRecoverableBatch())
        assertEquals(listOf(0), cleaned)
        assertFalse(runtime.discard(batchID, sink))
        assertEquals(listOf(0), cleaned)
    }

    @Test
    fun crashAfterPublishReconcilesLocallyWithoutCameraGateway() = runBlocking {
        val identity = sessionIdentity()
        val sink = CrashAfterPublishSink(journal)
        val runtime = CameraDownloadRuntime(journal, clock = { 100L })

        val firstAttempt = runCatching {
            runtime.execute(
                gateway = RecordingDownloadGateway(identity, mutableListOf()),
                request = DownloadBatchRequest(
                    origin = DownloadBatchOrigin.GALLERY_MANUAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                    entitlementLeaseID = "lease-local",
                    items = listOf(DownloadItemRequest(media(identity, 1), DownloadTransferMode.ORIGINAL)),
                ),
                sink = sink,
            )
        }
        assertTrue(firstAttempt.isFailure)
        val batchID = requireNotNull(journal.findRecoverableBatch()).batchID
        val failedCommit = requireNotNull(journal.downloadCommit(journal.downloadItems(batchID).single().itemID))
        assertEquals(DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, failedCommit.commitStage)
        assertTrue(failedCommit.providerUri?.startsWith("content://media/") == true)
        assertEquals("java.lang.IllegalStateException", failedCommit.errorClass)
        assertEquals(0, sink.abortCalls)
        journal.persistRuntimeRecovery(
            RuntimeRecoveryJournalRecord(
                lastStopCause = "PROCESS_DEATH",
                lastSessionID = identity.sessionID,
                lastGeneration = identity.generation,
                cameraRecoveryRequired = false,
                activeBatchID = batchID,
                updatedAtEpochMillis = 150L,
            ),
        )

        assertEquals(
            LocalDownloadReconcileResult.Completed,
            CameraDownloadRuntime(journal, clock = { 200L }).reconcileLocal(batchID, sink),
        )
        assertEquals(1, sink.publishCalls)
        assertEquals(identity.sessionID.toString(), sink.lastIntent?.telemetryContext?.sessionID?.value)
        assertEquals(identity.generation, sink.lastIntent?.telemetryContext?.generation)
        assertEquals(CameraRuntimeExecutionState.RECOVERING, sink.lastIntent?.telemetryContext?.executionState)
        assertEquals(batchID.toString(), sink.lastIntent?.telemetryCorrelations?.batchID?.value)
        assertEquals(DownloadCommitJournalPhase.COMPLETED, journal.downloadCommit(journal.downloadItems(batchID).single().itemID)?.commitStage)
    }

    @Test
    fun compressedRecoveryUsesTransferredLengthEvenWhenOriginalIsLarger() = runBlocking {
        val identity = sessionIdentity()
        val sink = CrashAfterPublishSink(journal)
        val runtime = CameraDownloadRuntime(journal)
        val original = media(identity, 1)
        val selected = original.copy(identity = original.identity.copy(size = 120))
        val request = DownloadBatchRequest(
            origin = DownloadBatchOrigin.GALLERY_MANUAL,
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
            entitlementLeaseID = "compressed",
            items = listOf(DownloadItemRequest(selected, DownloadTransferMode.COMPRESSED)),
        )
        assertTrue(runCatching {
            runtime.execute(RecordingDownloadGateway(identity, mutableListOf()), request, sink)
        }.isFailure)
        val batch = requireNotNull(journal.findRecoverableBatch())
        assertEquals(LocalDownloadReconcileResult.Completed, runtime.reconcileLocal(batch.batchID, sink))
        assertEquals(3L, sink.lastIntent?.expectedBytes)
        assertEquals(3L, journal.downloadItems(batch.batchID).single().bytesTransferred)
        assertEquals(1, sink.publishCalls)
    }

    private class RecordingDownloadGateway(
        override val identity: CameraSessionIdentity,
        private val events: MutableList<String>,
    ) : DownloadMediaGateway {
        override val capabilities = CameraMediaCapabilities.wifiPtpDefaults()

        override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long {
            events += "write:${media.locator.objectHandle}"
            return sink.withOutputStream { output ->
                output.write(byteArrayOf(1, 2, 3))
                3L
            }
        }

        override suspend fun writeCompressed(media: CameraMediaReference, sink: CameraDownloadSink): Long =
            writeOriginal(media, sink)
    }

    private class RecordingDownloadSink(
        private val events: MutableList<String>,
        private val intents: MutableList<DownloadSinkIntent>? = null,
    ) : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE

        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
            intents?.add(intent)
            events += "allocate:${intent.ordinal}"
            return object : DownloadAllocation {
                override val stagingDescriptor = "content://pending/${intent.itemID}"
                override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T =
                    block(OutputStream.nullOutputStream())

                override suspend fun commit(expectedBytes: Long): DownloadCommitResult {
                    events += "commit:${intent.ordinal}"
                    return DownloadCommitResult(
                        finalUri = "content://final/${intent.itemID}",
                        verifiedSize = expectedBytes,
                        verifiedHash = null,
                    )
                }

                override suspend fun abort() = Unit
            }
        }

        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ): DownloadReconciliation = DownloadReconciliation.Allocate
    }

    private class FailingDownloadSink(private val failure: Throwable) : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE
        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation = throw failure
        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ): DownloadReconciliation = DownloadReconciliation.Allocate
    }

    private class CrashAfterPublishSink(private val journal: RoomRuntimeJournal) : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE
        var published = false
        var publishCalls = 0
        var abortCalls = 0
        var lastIntent: DownloadSinkIntent? = null

        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation = object : DownloadAllocation {
            override val stagingDescriptor = "/files/camera-download-staging/${intent.itemID}.staging"
            override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T = block(OutputStream.nullOutputStream())
            override suspend fun prepareProvider() = "content://media/${intent.itemID}"
            override suspend fun copyToProvider() {
                val persisted = requireNotNull(journal.downloadCommit(intent.itemID))
                assertEquals(DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, persisted.commitStage)
                assertEquals("content://media/${intent.itemID}", persisted.providerUri)
            }
            override suspend fun publishAndReadback(expectedBytes: Long): DownloadCommitResult {
                publishCalls += 1
                published = true
                error("simulated process death after provider publish")
            }
            override suspend fun commit(expectedBytes: Long): DownloadCommitResult = error("split commit required")
            override suspend fun abort() {
                abortCalls += 1
            }
        }

        override suspend fun reconcile(
            intent: DownloadSinkIntent,
            persistedPhase: DownloadCommitJournalPhase,
            stagingDescriptor: String?,
            finalUri: String?,
        ): DownloadReconciliation {
            lastIntent = intent
            return if (published) {
            DownloadReconciliation.AlreadyCommitted(requireNotNull(finalUri))
        } else {
            DownloadReconciliation.Allocate
        }
        }
    }

    private fun sessionIdentity() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 1,
    )

    private fun media(
        identity: CameraSessionIdentity,
        handle: Long,
        strength: CameraMediaIdentityStrength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        filename: String = "DSCF%04d.JPG".format(handle),
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = identity.cameraID,
            storageIdentity = "storage-1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 3,
            captureDate = "20260802T100000",
            filename = filename,
            strength = strength,
        ),
        locator = CameraMediaLocator(identity.sessionID, 1, handle),
    )
}
