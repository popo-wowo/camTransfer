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
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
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
        val commitPhases = completedItems.map { journal.downloadCommit(it.itemID)?.phase }
        assertTrue(commitPhases.all { it == DownloadCommitJournalPhase.COMPLETED })
        assertNull(journal.findRecoverableBatch())
        assertEquals(DownloadRuntimeState.Completed(batchID), runtime.state.value)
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
    ) : DownloadSink {
        override val sinkType = DownloadSinkType.MEDIA_STORE

        override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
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
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = identity.cameraID,
            storageIdentity = "storage-1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 3,
            captureDate = "20260802T100000",
            filename = "DSCF%04d.JPG".format(handle),
            strength = strength,
        ),
        locator = CameraMediaLocator(identity.sessionID, 1, handle),
    )
}
