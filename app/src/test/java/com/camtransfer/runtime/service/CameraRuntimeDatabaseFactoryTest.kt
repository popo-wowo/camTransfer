package com.camtransfer.runtime.service

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.camtransfer.persistence.CamTransferDatabase
import java.util.UUID
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraRuntimeDatabaseFactoryTest {
    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CamTransferDatabase::class.java,
    )

    @Test
    fun productionFactoryMigratesVersion1ThroughVersion4() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "runtime-factory-${UUID.randomUUID()}"
        migrationHelper.createDatabase(databaseName, 1).close()

        val database = CameraRuntimeDatabaseFactory.open(context, databaseName)
        try {
            database.openHelper.writableDatabase.query("PRAGMA table_info(download_batch)").use { cursor ->
                val names = buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
                assertTrue("transferMode belongs to download_item, not download_batch", "attemptKind" in names)
                assertTrue("origin" in names)
                assertTrue("entitlementLeaseID" in names)
            }
            database.openHelper.writableDatabase.query("PRAGMA table_info(download_item)").use { cursor ->
                val names = buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
                assertTrue("transferMode" in names)
            }
            database.openHelper.writableDatabase.query("PRAGMA table_info(download_commit)").use { cursor ->
                val names = buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
                assertTrue("stagingUriOrPath" in names)
                assertTrue("commitPhase" in names)
                assertTrue("providerUri" in names)
                assertTrue("errorClass" in names)
                assertTrue("errorMessage" in names)
                assertTrue("providerUpdateCount" in names)
                assertTrue("expectedBytes" in names)
                assertTrue("actualBytes" in names)
            }
            database.openHelper.writableDatabase.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
                val names = buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                assertTrue("runtime_recovery" in names)
            }
            assertEquals(4, database.openHelper.readableDatabase.version)
        } finally {
            database.close()
        }
        context.deleteDatabase(databaseName)
    }

    @Test
    fun productionServiceWiresRoomJournalAndSinkWhileRuntimeOwnsForegroundLocalReconcile() {
        val source = listOf(
            File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt"),
            File("app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt"),
        ).first { it.exists() }.readText()

        assertTrue(source.contains("RoomRuntimeJournal(database)"))
        assertTrue(source.contains("ConfiguredDownloadSinkFactory(applicationContext, folderSettingsStore, telemetry)"))
        assertTrue(!source.contains("reconcileLocal(it.batchID, mediaStoreSink)"))
        val runtime = File("src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt").readText()
        assertTrue(runtime.contains("downloadRuntime.reconcileLocal(batch.batchID, recoverySink)"))
        assertTrue(runtime.contains("CameraRecoveryState.LocalCommitRecovering"))
    }
}
