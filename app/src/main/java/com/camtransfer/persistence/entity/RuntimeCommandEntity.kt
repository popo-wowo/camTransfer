package com.camtransfer.persistence.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "runtime_command",
    indices = [
        Index(
            value = ["commandType", "idempotencyKey"],
            unique = true,
        ),
    ],
)
data class RuntimeCommandEntity(
    @PrimaryKey val commandID: String,
    val commandType: String,
    val idempotencyKey: String,
    val payloadFingerprint: String,
    val state: String,
    val resultReference: String?,
    val acceptedAtEpochMillis: Long,
    val completedAtEpochMillis: Long?,
)
