package com.camtransfer.runtime.service

import android.content.Context
import androidx.room.Room
import com.camtransfer.persistence.CamTransferDatabase

object CameraRuntimeDatabaseFactory {
    fun open(context: Context, databaseName: String): CamTransferDatabase =
        Room.databaseBuilder(context, CamTransferDatabase::class.java, databaseName)
            .addMigrations(
                CamTransferDatabase.MIGRATION_1_2,
                CamTransferDatabase.MIGRATION_2_3,
                CamTransferDatabase.MIGRATION_3_4,
            )
            .build()
}
