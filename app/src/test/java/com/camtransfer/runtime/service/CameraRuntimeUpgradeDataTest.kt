package com.camtransfer.runtime.service

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.camtransfer.download.CameraDownloadRuntime
import com.camtransfer.download.DownloadReconciliation
import com.camtransfer.download.DownloadSink
import com.camtransfer.download.DownloadSinkIntent
import com.camtransfer.download.DownloadSinkType
import com.camtransfer.download.LocalDownloadReconcileResult
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.persistence.RuntimeCommandAdmission
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraRuntimeUpgradeDataTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), CamTransferDatabase::class.java)

    private val commandID = UUID.randomUUID()
    private val batchID = UUID.randomUUID()
    private val itemID = UUID.randomUUID()
    private val uri = "content://media/external/images/media/33"
    private val staging = "/files/camera-download-staging/fixture.staging"

    @Test fun migrateVersion1WithPartialAllocation() = verifyUpgrade(1, "SINK_ALLOCATED", DownloadCommitJournalPhase.STAGING_ALLOCATED)
    @Test fun migrateVersion2WithVerifiedTransfer() = verifyUpgrade(2, "BYTES_COMPLETE", DownloadCommitJournalPhase.TRANSFER_VERIFIED)
    @Test fun migrateVersion3WithPublishedObject() = verifyUpgrade(3, "PROVIDER_COMMITTED", DownloadCommitJournalPhase.COMMIT_PUBLISHED)
    @Test fun reopenVersion4WithProviderUri() = verifyUpgrade(4, "PROVIDER_URI_PERSISTED", DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED)

    private fun verifyUpgrade(version: Int, legacyPhase: String, phase: DownloadCommitJournalPhase) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "runtime-upgrade-${UUID.randomUUID()}"
        val expectedUri = if (version >= 3) uri else null
        try {
            helper.createDatabase(name, version).use { db -> seed(db, version, legacyPhase, expectedUri) }
            repeat(2) {
                val db = CameraRuntimeDatabaseFactory.open(context, name)
                try {
                    val journal = RoomRuntimeJournal(db)
                    val envelope = CameraRuntimeCommandEnvelope(UUID.randomUUID(), "pair-fixture", "pair", CameraRuntimeCommand.PairAndConnect)
                    // A write interrupted after acceptance has an unknown result. A retry must not execute it.
                    assertEquals(RuntimeCommandAdmission.Replay(commandID, null), journal.acceptCommand(envelope, 99))
                    val batch = requireNotNull(journal.findRecoverableBatch())
                    assertEquals(batchID, batch.batchID)
                    assertEquals("lease-a", batch.entitlementLeaseID)
                    assertEquals("GALLERY_MANUAL", batch.rootOrigin)
                    assertEquals(if (version >= 3) "RECOVERY" else "NORMAL", batch.attemptKind)
                    val item = journal.downloadItems(batchID).single()
                    assertEquals(itemID, item.itemID)
                    assertEquals(DownloadItemJournalState.COMMITTING, item.state)
                    assertEquals(if (version == 1) "ORIGINAL" else "COMPRESSED", item.transferMode)
                    val commit = requireNotNull(journal.downloadCommit(itemID))
                    assertEquals(staging, commit.appStagingPath)
                    assertEquals(expectedUri, commit.providerUri)
                    assertEquals(phase, commit.commitStage)
                    assertEquals("old-uri", journal.downloadedMedia("camera", "complete")?.uri)
                    // Provider evidence is unavailable here. Local recovery can request a new session
                    // but cannot turn a legacy phase or an old URI into a successful download.
                    var checks = 0
                    val unavailable = object : DownloadSink {
                        override val sinkType = DownloadSinkType.MEDIA_STORE
                        override suspend fun acquire(intent: DownloadSinkIntent) = error("unexpected allocation")
                        override suspend fun reconcile(
                            intent: DownloadSinkIntent,
                            persistedPhase: DownloadCommitJournalPhase,
                            stagingDescriptor: String?,
                            finalUri: String?,
                        ): DownloadReconciliation {
                            checks++
                            assertEquals("allocation-a", intent.externalAllocationKey)
                            assertEquals(phase, persistedPhase)
                            assertEquals(staging, stagingDescriptor)
                            assertEquals(expectedUri, finalUri)
                            return DownloadReconciliation.Allocate
                        }
                    }
                    assertEquals(LocalDownloadReconcileResult.CameraTransferRequired, CameraDownloadRuntime(journal).reconcileLocal(batchID, unavailable))
                    assertEquals(1, checks)
                    assertNull(journal.downloadedMedia("camera", "partial"))
                    assertEquals(commit, journal.downloadCommit(itemID))
                } finally {
                    db.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun seed(db: SupportSQLiteDatabase, version: Int, phase: String, existingUri: String?) {
        db.execSQL(
            "INSERT INTO runtime_command VALUES (?, 'PAIR_AND_CONNECT', 'pair-fixture', 'pair', 'ACCEPTED', NULL, 1, NULL)",
            arrayOf(commandID.toString()),
        )
        val attemptColumn = if (version >= 3) ",attemptKind" else ""
        val attemptValue = if (version >= 3) ",'RECOVERY'" else ""
        db.execSQL(
            """INSERT INTO download_batch(batchID,cameraID,origin,completionPolicy,entitlementLeaseID,state,stateVersion,createdAtEpochMillis,updatedAtEpochMillis$attemptColumn)
               VALUES (?, 'camera','GALLERY_MANUAL','KEEP_SESSION_AND_RETURN_GALLERY','lease-a','PAUSED',2,1,2$attemptValue)""",
            arrayOf(batchID.toString()),
        )
        val modeColumn = if (version >= 2) ",transferMode" else ""
        val modeValue = if (version >= 2) ",'COMPRESSED'" else ""
        db.execSQL(
            """INSERT INTO download_item(itemID,batchID,ordinal,batchMediaKey,stableMediaKey,identityStrength,state,stateVersion,bytesTransferred,expectedBytes,updatedAtEpochMillis$modeColumn)
               VALUES (?,?,0,'partial','partial','STORAGE_PATH_EXACT','COMMITTING',3,10,10,2$modeValue)""",
            arrayOf(itemID.toString(), batchID.toString()),
        )
        db.execSQL(
            """INSERT INTO download_commit(itemID,externalAllocationKey,sinkType,targetDescriptor,stagingUriOrPath,finalUri,commitPhase,phaseVersion,verifiedSize,verifiedHash)
               VALUES (?,'allocation-a','MEDIA_STORE','Pictures/CamTransfer/A.JPG',?,?,?,2,10,NULL)""",
            arrayOf(itemID.toString(), staging, existingUri, phase),
        )
        db.execSQL("INSERT INTO downloaded_media VALUES ('camera','complete','old-uri',1,1)")
        if (version == 4) db.execSQL("UPDATE download_commit SET providerUri=finalUri")
    }
}
