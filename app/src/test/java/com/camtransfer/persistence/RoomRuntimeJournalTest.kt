package com.camtransfer.persistence

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomRuntimeJournalTest {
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
            origin = "GALLERY_MANUAL",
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
