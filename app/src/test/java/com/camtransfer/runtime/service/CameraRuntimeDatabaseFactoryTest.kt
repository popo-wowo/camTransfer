package com.camtransfer.runtime.service

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.camtransfer.persistence.CamTransferDatabase
import java.util.UUID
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
    fun productionFactoryMigratesVersion1ThroughVersion3() {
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
            assertEquals(3, database.openHelper.readableDatabase.version)
        } finally {
            database.close()
        }
        context.deleteDatabase(databaseName)
    }
}
