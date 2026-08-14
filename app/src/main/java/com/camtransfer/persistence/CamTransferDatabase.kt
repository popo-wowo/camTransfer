package com.camtransfer.persistence

import androidx.room.Database
import androidx.room.migration.Migration
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.camtransfer.persistence.dao.DownloadJournalDao
import com.camtransfer.persistence.dao.RuntimeCommandDao
import com.camtransfer.persistence.dao.RuntimeRecoveryDao
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadCommitEntity
import com.camtransfer.persistence.entity.DownloadItemEntity
import com.camtransfer.persistence.entity.DownloadedMediaEntity
import com.camtransfer.persistence.entity.RuntimeCommandEntity
import com.camtransfer.persistence.entity.RuntimeRecoveryEntity

@Database(
    entities = [
        RuntimeCommandEntity::class,
        DownloadBatchEntity::class,
        DownloadItemEntity::class,
        DownloadCommitEntity::class,
        DownloadedMediaEntity::class,
        RuntimeRecoveryEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
abstract class CamTransferDatabase : RoomDatabase() {
    abstract fun runtimeCommandDao(): RuntimeCommandDao
    abstract fun downloadJournalDao(): DownloadJournalDao
    abstract fun runtimeRecoveryDao(): RuntimeRecoveryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE download_item ADD COLUMN transferMode TEXT NOT NULL DEFAULT 'ORIGINAL'",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE download_batch ADD COLUMN attemptKind TEXT NOT NULL DEFAULT 'NORMAL'",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE download_commit ADD COLUMN providerUri TEXT")
                database.execSQL("ALTER TABLE download_commit ADD COLUMN errorClass TEXT")
                database.execSQL("ALTER TABLE download_commit ADD COLUMN errorMessage TEXT")
                database.execSQL("ALTER TABLE download_commit ADD COLUMN providerUpdateCount INTEGER")
                database.execSQL("ALTER TABLE download_commit ADD COLUMN expectedBytes INTEGER")
                database.execSQL("ALTER TABLE download_commit ADD COLUMN actualBytes INTEGER")
                database.execSQL("UPDATE download_commit SET providerUri = finalUri WHERE finalUri IS NOT NULL")
                database.execSQL("UPDATE download_commit SET commitPhase = 'STAGING_ALLOCATED' WHERE commitPhase = 'SINK_ALLOCATED'")
                database.execSQL("UPDATE download_commit SET commitPhase = 'TRANSFER_VERIFIED' WHERE commitPhase = 'BYTES_COMPLETE'")
                database.execSQL("UPDATE download_commit SET commitPhase = 'COMMIT_PUBLISHED' WHERE commitPhase = 'PROVIDER_COMMITTED'")
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS runtime_recovery (
                        id INTEGER NOT NULL,
                        lastStopCause TEXT NOT NULL,
                        lastSessionID TEXT,
                        lastGeneration INTEGER NOT NULL,
                        cameraRecoveryRequired INTEGER NOT NULL,
                        activeBatchID TEXT,
                        updatedAtEpochMillis INTEGER NOT NULL,
                        PRIMARY KEY(id)
                    )
                    """.trimIndent(),
                )
            }
        }
    }
}
