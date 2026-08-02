package com.camtransfer.persistence

import androidx.room.withTransaction
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadItemEntity
import com.camtransfer.persistence.entity.RuntimeCommandEntity
import com.camtransfer.runtime.AcceptedCameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraRuntimeCommandReplayPolicy
import com.camtransfer.runtime.CameraRuntimeReplayDecision
import java.util.UUID

class RoomRuntimeJournal(
    private val database: CamTransferDatabase,
) : RuntimeJournal {
    private val commandDao = database.runtimeCommandDao()
    private val downloadDao = database.downloadJournalDao()

    override suspend fun acceptCommand(
        envelope: CameraRuntimeCommandEnvelope,
        acceptedAtEpochMillis: Long,
    ): RuntimeCommandAdmission = database.withTransaction {
        val inserted = commandDao.insert(
            RuntimeCommandEntity(
                commandID = envelope.commandID.toString(),
                commandType = envelope.command.type.name,
                idempotencyKey = envelope.idempotencyKey,
                payloadFingerprint = envelope.payloadFingerprint,
                state = COMMAND_STATE_ACCEPTED,
                resultReference = null,
                acceptedAtEpochMillis = acceptedAtEpochMillis,
                completedAtEpochMillis = null,
            ),
        )
        if (inserted != INSERT_CONFLICT) {
            return@withTransaction RuntimeCommandAdmission.Accepted(envelope.commandID)
        }

        val existing = checkNotNull(
            commandDao.find(
                commandType = envelope.command.type.name,
                idempotencyKey = envelope.idempotencyKey,
            ),
        ) { "runtime command insert conflicted without an idempotency record" }

        when (
            val decision = CameraRuntimeCommandReplayPolicy.decide(
                existing = AcceptedCameraRuntimeCommand(
                    commandID = UUID.fromString(existing.commandID),
                    commandType = envelope.command.type,
                    idempotencyKey = existing.idempotencyKey,
                    payloadFingerprint = existing.payloadFingerprint,
                    resultReference = existing.resultReference,
                ),
                commandType = envelope.command.type,
                idempotencyKey = envelope.idempotencyKey,
                payloadFingerprint = envelope.payloadFingerprint,
            )
        ) {
            CameraRuntimeReplayDecision.Execute -> error("existing command cannot execute again")
            is CameraRuntimeReplayDecision.Replay -> RuntimeCommandAdmission.Replay(
                commandID = decision.commandID,
                resultReference = decision.resultReference,
            )
            is CameraRuntimeReplayDecision.FingerprintConflict ->
                RuntimeCommandAdmission.FingerprintConflict(decision.existingCommandID)
        }
    }

    override suspend fun completeCommand(
        commandID: UUID,
        resultReference: String?,
        completedAtEpochMillis: Long,
    ) = database.withTransaction {
        val updated = commandDao.complete(
                commandID = commandID.toString(),
                resultReference = resultReference,
                completedAtEpochMillis = completedAtEpochMillis,
            )
        if (updated == 1) return@withTransaction

        val existing = checkNotNull(commandDao.findByID(commandID.toString())) {
            "cannot complete unknown runtime command $commandID"
        }
        check(
            existing.state == COMMAND_STATE_COMPLETED &&
                existing.resultReference == resultReference
        ) { "completed runtime command result cannot be overwritten: $commandID" }
    }

    override suspend fun createDownloadBatch(
        batch: DownloadBatchJournalRecord,
        items: List<DownloadItemJournalRecord>,
    ) {
        require(items.isNotEmpty()) { "download batch must contain at least one item" }
        require(items.all { it.batchID == batch.batchID }) {
            "every download item must belong to the batch"
        }
        require(items.map { it.ordinal }.distinct().size == items.size) {
            "download item ordinals must be unique within a batch"
        }
        require(items.map { it.batchMediaKey }.distinct().size == items.size) {
            "download item media keys must be unique within a batch"
        }

        database.withTransaction {
            check(downloadDao.countBatchesInStates(RECOVERABLE_BATCH_STATES) == 0) {
                "only one non-terminal download batch may exist"
            }
            downloadDao.insertBatch(batch.toEntity())
            downloadDao.insertItems(items.map { it.toEntity() })
        }
    }

    override suspend fun compareAndSetDownloadItemState(
        itemID: UUID,
        expectedStateVersion: Long,
        newState: DownloadItemJournalState,
        bytesTransferred: Long,
        updatedAtEpochMillis: Long,
    ): Boolean {
        require(bytesTransferred >= 0) { "bytesTransferred must not be negative" }
        return downloadDao.compareAndSetItemState(
            itemID = itemID.toString(),
            expectedStateVersion = expectedStateVersion,
            newState = newState.name,
            bytesTransferred = bytesTransferred,
            updatedAtEpochMillis = updatedAtEpochMillis,
        ) == 1
    }

    override suspend fun downloadItem(itemID: UUID): DownloadItemJournalRecord? =
        downloadDao.findItem(itemID.toString())?.toRecord()

    override suspend fun findRecoverableBatch(): DownloadBatchJournalRecord? =
        downloadDao.findFirstBatchInStates(RECOVERABLE_BATCH_STATES)?.toRecord()

    private fun DownloadBatchJournalRecord.toEntity(): DownloadBatchEntity = DownloadBatchEntity(
        batchID = batchID.toString(),
        cameraID = cameraID,
        origin = origin,
        completionPolicy = completionPolicy,
        entitlementLeaseID = entitlementLeaseID,
        state = state.name,
        stateVersion = stateVersion,
        createdAtEpochMillis = createdAtEpochMillis,
        updatedAtEpochMillis = updatedAtEpochMillis,
    )

    private fun DownloadBatchEntity.toRecord(): DownloadBatchJournalRecord =
        DownloadBatchJournalRecord(
            batchID = UUID.fromString(batchID),
            cameraID = cameraID,
            origin = origin,
            completionPolicy = completionPolicy,
            entitlementLeaseID = entitlementLeaseID,
            state = DownloadBatchJournalState.valueOf(state),
            stateVersion = stateVersion,
            createdAtEpochMillis = createdAtEpochMillis,
            updatedAtEpochMillis = updatedAtEpochMillis,
        )

    private fun DownloadItemJournalRecord.toEntity(): DownloadItemEntity = DownloadItemEntity(
        itemID = itemID.toString(),
        batchID = batchID.toString(),
        ordinal = ordinal,
        batchMediaKey = batchMediaKey,
        stableMediaKey = stableMediaKey,
        identityStrength = identityStrength,
        state = state.name,
        stateVersion = stateVersion,
        bytesTransferred = bytesTransferred,
        expectedBytes = expectedBytes,
        updatedAtEpochMillis = updatedAtEpochMillis,
    )

    private fun DownloadItemEntity.toRecord(): DownloadItemJournalRecord =
        DownloadItemJournalRecord(
            itemID = UUID.fromString(itemID),
            batchID = UUID.fromString(batchID),
            ordinal = ordinal,
            batchMediaKey = batchMediaKey,
            stableMediaKey = stableMediaKey,
            identityStrength = identityStrength,
            state = DownloadItemJournalState.valueOf(state),
            stateVersion = stateVersion,
            bytesTransferred = bytesTransferred,
            expectedBytes = expectedBytes,
            updatedAtEpochMillis = updatedAtEpochMillis,
        )

    private companion object {
        const val INSERT_CONFLICT = -1L
        const val COMMAND_STATE_ACCEPTED = "ACCEPTED"
        const val COMMAND_STATE_COMPLETED = "COMPLETED"
        val RECOVERABLE_BATCH_STATES = listOf(
            DownloadBatchJournalState.QUEUED,
            DownloadBatchJournalState.ACTIVE,
            DownloadBatchJournalState.STOPPING,
            DownloadBatchJournalState.PAUSED,
            DownloadBatchJournalState.RECOVERING,
            DownloadBatchJournalState.FAILED_RECOVERABLE,
        ).map(DownloadBatchJournalState::name)
    }
}
