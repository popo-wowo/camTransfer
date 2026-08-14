package com.camtransfer.persistence

import androidx.room.Database
import androidx.room.migration.Migration
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.camtransfer.persistence.dao.DownloadJournalDao
import com.camtransfer.persistence.dao.RuntimeCommandDao
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadCommitEntity
import com.camtransfer.persistence.entity.DownloadItemEntity
import com.camtransfer.persistence.entity.DownloadedMediaEntity
import com.camtransfer.persistence.entity.RuntimeCommandEntity

@Database(
    entities = [
        RuntimeCommandEntity::class,
        DownloadBatchEntity::class,
        DownloadItemEntity::class,
        DownloadCommitEntity::class,
        DownloadedMediaEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class CamTransferDatabase : RoomDatabase() {
    abstract fun runtimeCommandDao(): RuntimeCommandDao
    abstract fun downloadJournalDao(): DownloadJournalDao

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
    }
}
