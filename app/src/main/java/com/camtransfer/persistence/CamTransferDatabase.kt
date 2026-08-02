package com.camtransfer.persistence

import androidx.room.Database
import androidx.room.RoomDatabase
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
    version = 1,
    exportSchema = true,
)
abstract class CamTransferDatabase : RoomDatabase() {
    abstract fun runtimeCommandDao(): RuntimeCommandDao
    abstract fun downloadJournalDao(): DownloadJournalDao
}
