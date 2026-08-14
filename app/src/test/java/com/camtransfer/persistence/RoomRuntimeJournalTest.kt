package com.camtransfer.persistence

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomRuntimeJournalTest {
    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CamTransferDatabase::class.java,
    )
    private lateinit var database: CamTransferDatabase
    private lateinit var journal: RuntimeJournal

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, CamTransferDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomRuntimeJournal(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun acceptedCommandIsReplayedAfterCompletionWithoutSecondAcceptance() = runBlocking {
        val envelope = commandEnvelope(
            key = "connect-camera-a",
            fingerprint = "sha256:camera-a",
        )

        assertEquals(
            RuntimeCommandAdmission.Accepted(envelope.commandID),
            journal.acceptCommand(envelope, acceptedAtEpochMillis = 100),
        )
        journal.completeCommand(
            commandID = envelope.commandID,
            resultReference = "session-1",
            completedAtEpochMillis = 200,
        )

        val replay = journal.acceptCommand(
            envelope.copy(commandID = UUID.randomUUID()),
            acceptedAtEpochMillis = 300,
        )

        assertEquals(
            RuntimeCommandAdmission.Replay(
                commandID = envelope.commandID,
                resultReference = "session-1",
            ),
            replay,
        )
    }

    @Test
    fun sameCommandKeyWithDifferentPayloadIsRejected() = runBlocking {
        val first = commandEnvelope(
            key = "manual-download",
            fingerprint = "sha256:batch-a",
        )
        journal.acceptCommand(first, acceptedAtEpochMillis = 100)

        val conflict = journal.acceptCommand(
            first.copy(
                commandID = UUID.randomUUID(),
                payloadFingerprint = "sha256:batch-b",
            ),
            acceptedAtEpochMillis = 200,
        )

        assertEquals(
            RuntimeCommandAdmission.FingerprintConflict(first.commandID),
            conflict,
        )
    }

    @Test
    fun completedCommandResultCannotBeOverwrittenByLateCompletion() = runBlocking {
        val envelope = commandEnvelope(
            key = "connect-camera-a",
            fingerprint = "sha256:camera-a",
        )
        journal.acceptCommand(envelope, acceptedAtEpochMillis = 100)
        journal.completeCommand(
            commandID = envelope.commandID,
            resultReference = "session-1",
            completedAtEpochMillis = 200,
        )

        val lateCompletion = runCatching {
            journal.completeCommand(
                commandID = envelope.commandID,
                resultReference = "session-stale",
                completedAtEpochMillis = 300,
            )
        }

        assertTrue(lateCompletion.isFailure)
        assertEquals(
            RuntimeCommandAdmission.Replay(envelope.commandID, "session-1"),
            journal.acceptCommand(
                envelope.copy(commandID = UUID.randomUUID()),
                acceptedAtEpochMillis = 400,
            ),
        )
    }

    @Test
    fun staleItemStateVersionCannotOverwriteNewerState() = runBlocking {
        val fixture = createBatchFixture()
        journal.createDownloadBatch(fixture.batch, fixture.items)

        assertTrue(
            journal.compareAndSetDownloadItemState(
                itemID = fixture.items.single().itemID,
                expectedStateVersion = 0,
                newState = DownloadItemJournalState.TRANSFERRING,
                bytesTransferred = 128,
                updatedAtEpochMillis = 200,
            ),
        )
        assertFalse(
            journal.compareAndSetDownloadItemState(
                itemID = fixture.items.single().itemID,
                expectedStateVersion = 0,
                newState = DownloadItemJournalState.COMPLETED,
                bytesTransferred = 1024,
                updatedAtEpochMillis = 300,
            ),
        )

        assertEquals(
            DownloadItemJournalRecord(
                itemID = fixture.items.single().itemID,
                batchID = fixture.batch.batchID,
                ordinal = 0,
                batchMediaKey = "stable-media-a",
                stableMediaKey = "stable-media-a",
                identityStrength = "STORAGE_PATH_EXACT",
                state = DownloadItemJournalState.TRANSFERRING,
                stateVersion = 1,
                bytesTransferred = 128,
                expectedBytes = 1024,
                updatedAtEpochMillis = 200,
            ),
            journal.downloadItem(fixture.items.single().itemID),
        )
    }

    @Test
    fun staleBatchStateVersionCannotOverwriteCompletedBatch() = runBlocking {
        val fixture = createBatchFixture()
        journal.createDownloadBatch(fixture.batch, fixture.items)

        assertTrue(
            journal.compareAndSetDownloadBatchState(
                batchID = fixture.batch.batchID,
                expectedStateVersion = 0,
                newState = DownloadBatchJournalState.COMPLETED,
                updatedAtEpochMillis = 200,
            ),
        )
        assertFalse(
            journal.compareAndSetDownloadBatchState(
                batchID = fixture.batch.batchID,
                expectedStateVersion = 0,
                newState = DownloadBatchJournalState.FAILED_RECOVERABLE,
                updatedAtEpochMillis = 300,
            ),
        )
        assertEquals(null, journal.findRecoverableBatch())
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateBatchOrdinalIsRejectedBeforeRoomWrite() = runBlocking {
        val fixture = createBatchFixture()
        journal.createDownloadBatch(
            fixture.batch,
            listOf(
                fixture.items.single(),
                fixture.items.single().copy(
                    itemID = UUID.randomUUID(),
                    batchMediaKey = "stable-media-b",
                ),
            ),
        )
    }

    @Test(expected = IllegalStateException::class)
    fun secondNonTerminalBatchIsRejected() = runBlocking {
        val first = createBatchFixture()
        val second = createBatchFixture()

        journal.createDownloadBatch(first.batch, first.items)
        journal.createDownloadBatch(second.batch, second.items)
    }

    @Test
    fun recoverableBatchSurvivesJournalReconstruction() = runBlocking {
        val fixture = createBatchFixture()
        journal.createDownloadBatch(fixture.batch, fixture.items)

        val reconstructed = RoomRuntimeJournal(database)

        assertEquals(fixture.batch, reconstructed.findRecoverableBatch())
    }

    @Test
    fun attemptKindRoundTripsWithoutRenamingOriginColumn() = runBlocking {
        val fixture = createBatchFixture().let {
            it.copy(batch = it.batch.copy(attemptKind = "RECOVERY"))
        }

        journal.createDownloadBatch(fixture.batch, fixture.items)

        val persisted = requireNotNull(journal.downloadBatch(fixture.batch.batchID))
        assertEquals("GALLERY_MANUAL", persisted.rootOrigin)
        assertEquals("RECOVERY", persisted.attemptKind)
        assertEquals("lease-a", persisted.entitlementLeaseID)
    }

    @Test
    fun migration2To3PreservesOriginAndDefaultsAttemptKind() {
        val databaseName = "runtime-journal-migration-${UUID.randomUUID()}"
        migrationHelper.createDatabase(databaseName, 2).apply {
            execSQL(
                """
                INSERT INTO download_batch(
                    batchID, cameraID, origin, completionPolicy, entitlementLeaseID,
                    state, stateVersion, createdAtEpochMillis, updatedAtEpochMillis
                ) VALUES('batch-old', 'camera-a', 'QUICK_DOWNLOAD',
                    'DISCONNECT_AFTER_COMPLETION', 'lease-old', 'PAUSED', 0, 1, 1)
                """.trimIndent(),
            )
            close()
        }

        val migrated = migrationHelper.runMigrationsAndValidate(
            databaseName,
            3,
            true,
            CamTransferDatabase.MIGRATION_2_3,
        )

        migrated.query(
            "SELECT origin, attemptKind, entitlementLeaseID FROM download_batch WHERE batchID='batch-old'",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("QUICK_DOWNLOAD", cursor.getString(0))
            assertEquals("NORMAL", cursor.getString(1))
            assertEquals("lease-old", cursor.getString(2))
        }
        migrated.close()
    }

    @Test
    fun staleCommitPhaseCannotOverwriteNewerExternalSideEffect() = runBlocking {
        val fixture = createBatchFixture()
        val itemID = fixture.items.single().itemID
        journal.createDownloadBatch(fixture.batch, fixture.items)
        journal.persistDownloadCommit(
            DownloadCommitJournalRecord(
                itemID = itemID,
                externalAllocationKey = "allocation-$itemID",
                sinkType = "MEDIA_STORE",
                targetDescriptor = "Pictures/CamTransfer/DSCF0001.JPG",
                stagingUriOrPath = null,
                finalUri = null,
                phase = DownloadCommitJournalPhase.INTENT_PERSISTED,
                phaseVersion = 0,
                verifiedSize = null,
                verifiedHash = null,
            ),
        )

        assertTrue(
            journal.compareAndSetDownloadCommitPhase(
                itemID = itemID,
                expectedPhaseVersion = 0,
                newPhase = DownloadCommitJournalPhase.SINK_ALLOCATED,
                stagingUriOrPath = "content://pending/1",
                finalUri = null,
                verifiedSize = null,
                verifiedHash = null,
            ),
        )
        assertFalse(
            journal.compareAndSetDownloadCommitPhase(
                itemID = itemID,
                expectedPhaseVersion = 0,
                newPhase = DownloadCommitJournalPhase.COMPLETED,
                stagingUriOrPath = null,
                finalUri = "content://final/stale",
                verifiedSize = 1024,
                verifiedHash = "stale",
            ),
        )

        assertEquals(
            DownloadCommitJournalPhase.SINK_ALLOCATED,
            journal.downloadCommit(itemID)?.phase,
        )
        assertEquals(1L, journal.downloadCommit(itemID)?.phaseVersion)
    }

    @Test
    fun discardingRecoveryDeletesPendingBatchButPreservesCompletedHistory() = runBlocking {
        val fixture = createBatchFixture()
        journal.createDownloadBatch(fixture.batch, fixture.items)
        journal.recordDownloadedMedia(
            DownloadedMediaJournalRecord(
                cameraID = "camera-a",
                mediaKey = "stable-completed",
                uri = "content://completed/1",
                downloadedAtEpochMillis = 50,
                eligibleForCrossSessionHistory = true,
            ),
        )

        assertTrue(journal.discardRecoverableBatch(fixture.batch.batchID))

        assertEquals(null, journal.findRecoverableBatch())
        assertEquals(emptyList<DownloadItemJournalRecord>(), journal.downloadItems(fixture.batch.batchID))
        assertEquals(
            DownloadedMediaJournalRecord(
                cameraID = "camera-a",
                mediaKey = "stable-completed",
                uri = "content://completed/1",
                downloadedAtEpochMillis = 50,
                eligibleForCrossSessionHistory = true,
            ),
            journal.downloadedMedia("camera-a", "stable-completed"),
        )
    }

    private fun commandEnvelope(
        key: String,
        fingerprint: String,
    ): CameraRuntimeCommandEnvelope = CameraRuntimeCommandEnvelope(
        commandID = UUID.randomUUID(),
        idempotencyKey = key,
        payloadFingerprint = fingerprint,
        command = CameraRuntimeCommand.Connect(cameraID = "camera-a"),
    )

    private fun createBatchFixture(): DownloadBatchFixture {
        val batchID = UUID.randomUUID()
        val batch = DownloadBatchJournalRecord(
            batchID = batchID,
            cameraID = "camera-a",
            rootOrigin = "GALLERY_MANUAL",
            completionPolicy = "KEEP_SESSION_AND_RETURN_GALLERY",
            entitlementLeaseID = "lease-a",
            state = DownloadBatchJournalState.QUEUED,
            stateVersion = 0,
            createdAtEpochMillis = 100,
            updatedAtEpochMillis = 100,
        )
        val item = DownloadItemJournalRecord(
            itemID = UUID.randomUUID(),
            batchID = batchID,
            ordinal = 0,
            batchMediaKey = "stable-media-a",
            stableMediaKey = "stable-media-a",
            identityStrength = "STORAGE_PATH_EXACT",
            state = DownloadItemJournalState.QUEUED,
            stateVersion = 0,
            bytesTransferred = 0,
            expectedBytes = 1024,
            updatedAtEpochMillis = 100,
        )
        return DownloadBatchFixture(batch, listOf(item))
    }

    private data class DownloadBatchFixture(
        val batch: DownloadBatchJournalRecord,
        val items: List<DownloadItemJournalRecord>,
    )
}
