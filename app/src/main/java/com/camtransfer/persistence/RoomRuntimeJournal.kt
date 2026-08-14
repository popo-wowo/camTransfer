package com.camtransfer.persistence

import androidx.room.withTransaction
import com.camtransfer.persistence.entity.DownloadBatchEntity
import com.camtransfer.persistence.entity.DownloadCommitEntity
import com.camtransfer.persistence.entity.DownloadItemEntity
import com.camtransfer.persistence.entity.DownloadedMediaEntity
import com.camtransfer.persistence.entity.RuntimeCommandEntity
import com.camtransfer.persistence.entity.RuntimeRecoveryEntity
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
    private val recoveryDao = database.runtimeRecoveryDao()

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

    override suspend fun compareAndSetDownloadBatchState(
        batchID: UUID,
        expectedStateVersion: Long,
        newState: DownloadBatchJournalState,
        updatedAtEpochMillis: Long,
    ): Boolean = downloadDao.compareAndSetBatchState(
        batchID = batchID.toString(),
        expectedStateVersion = expectedStateVersion,
        newState = newState.name,
        updatedAtEpochMillis = updatedAtEpochMillis,
    ) == 1

    override suspend fun beginDownloadBatchRecoveryAttempt(
        batchID: UUID,
        expectedStateVersion: Long,
        updatedAtEpochMillis: Long,
    ): Boolean = downloadDao.beginRecoveryAttempt(
        batchID = batchID.toString(),
        expectedStateVersion = expectedStateVersion,
        updatedAtEpochMillis = updatedAtEpochMillis,
    ) == 1

    override suspend fun downloadBatch(batchID: UUID): DownloadBatchJournalRecord? =
        downloadDao.findBatch(batchID.toString())?.toRecord()

    override suspend fun downloadItem(itemID: UUID): DownloadItemJournalRecord? =
        downloadDao.findItem(itemID.toString())?.toRecord()

    override suspend fun downloadItems(batchID: UUID): List<DownloadItemJournalRecord> =
        downloadDao.findItems(batchID.toString()).map { it.toRecord() }

    override suspend fun persistDownloadCommit(commit: DownloadCommitJournalRecord) {
        require(commit.commitStage == DownloadCommitJournalPhase.INTENT_PERSISTED) {
            "new download commit must start at intentPersisted"
        }
        require(commit.phaseVersion == 0L) { "new download commit phaseVersion must be zero" }
        downloadDao.insertCommit(commit.toEntity())
    }

    override suspend fun compareAndSetDownloadCommitPhase(
        itemID: UUID,
        expectedPhaseVersion: Long,
        newPhase: DownloadCommitJournalPhase,
        appStagingPath: String?,
        providerUri: String?,
        finalUri: String?,
        verifiedSize: Long?,
        verifiedHash: String?,
    ): Boolean = database.withTransaction {
        val current = downloadDao.findCommit(itemID.toString()) ?: return@withTransaction false
        if (current.phaseVersion != expectedPhaseVersion) return@withTransaction false
        val currentPhase = DownloadCommitJournalPhase.valueOf(current.commitPhase)
        require(newPhase.ordinal == currentPhase.ordinal + 1) {
            "download commit phase must advance exactly one boundary"
        }
        downloadDao.compareAndSetCommitPhase(
            itemID = itemID.toString(),
            expectedPhaseVersion = expectedPhaseVersion,
            newPhase = newPhase.name,
            stagingUriOrPath = appStagingPath,
            providerUri = providerUri,
            finalUri = finalUri,
            verifiedSize = verifiedSize,
            verifiedHash = verifiedHash,
        ) == 1
    }

    override suspend fun recordDownloadCommitEvidence(
        itemID: UUID,
        errorClass: String?,
        errorMessage: String?,
        providerUpdateCount: Int?,
        expectedBytes: Long?,
        actualBytes: Long?,
    ) {
        check(
            downloadDao.updateCommitEvidence(
                itemID.toString(),
                errorClass,
                errorMessage,
                providerUpdateCount,
                expectedBytes,
                actualBytes,
            ) == 1,
        ) { "cannot update evidence for unknown download commit $itemID" }
    }

    override suspend fun downloadCommit(itemID: UUID): DownloadCommitJournalRecord? =
        downloadDao.findCommit(itemID.toString())?.toRecord()

    override suspend fun deleteDownloadCommit(itemID: UUID): Boolean =
        downloadDao.deleteCommit(itemID.toString()) == 1

    override suspend fun findRecoverableBatch(): DownloadBatchJournalRecord? =
        downloadDao.findFirstBatchInStates(RECOVERABLE_BATCH_STATES)?.toRecord()

    override suspend fun discardRecoverableBatch(batchID: UUID): Boolean =
        downloadDao.deleteBatchInStates(batchID.toString(), RECOVERABLE_BATCH_STATES) == 1

    override suspend fun recordDownloadedMedia(media: DownloadedMediaJournalRecord) {
        require(media.cameraID.isNotBlank()) { "cameraID must not be blank" }
        require(media.mediaKey.isNotBlank()) { "mediaKey must not be blank" }
        downloadDao.upsertDownloadedMedia(media.toEntity())
    }

    override suspend fun downloadedMedia(
        cameraID: String,
        mediaKey: String,
    ): DownloadedMediaJournalRecord? =
        downloadDao.findDownloadedMedia(cameraID, mediaKey)?.toRecord()

    override suspend fun persistRuntimeRecovery(record: RuntimeRecoveryJournalRecord) {
        recoveryDao.upsert(
            RuntimeRecoveryEntity(
                lastStopCause = record.lastStopCause,
                lastSessionID = record.lastSessionID?.toString(),
                lastGeneration = record.lastGeneration,
                cameraRecoveryRequired = record.cameraRecoveryRequired,
                activeBatchID = record.activeBatchID?.toString(),
                updatedAtEpochMillis = record.updatedAtEpochMillis,
            ),
        )
    }

    override suspend fun runtimeRecovery(): RuntimeRecoveryJournalRecord? = recoveryDao.find()?.let {
        RuntimeRecoveryJournalRecord(
            lastStopCause = it.lastStopCause,
            lastSessionID = it.lastSessionID?.let(UUID::fromString),
            lastGeneration = it.lastGeneration,
            cameraRecoveryRequired = it.cameraRecoveryRequired,
            activeBatchID = it.activeBatchID?.let(UUID::fromString),
            updatedAtEpochMillis = it.updatedAtEpochMillis,
        )
    }

    private fun DownloadBatchJournalRecord.toEntity(): DownloadBatchEntity = DownloadBatchEntity(
        batchID = batchID.toString(),
        cameraID = cameraID,
        origin = rootOrigin,
        attemptKind = attemptKind,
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
            rootOrigin = origin,
            attemptKind = attemptKind,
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
        transferMode = transferMode,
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
            transferMode = transferMode,
            state = DownloadItemJournalState.valueOf(state),
            stateVersion = stateVersion,
            bytesTransferred = bytesTransferred,
            expectedBytes = expectedBytes,
            updatedAtEpochMillis = updatedAtEpochMillis,
        )

    private fun DownloadCommitJournalRecord.toEntity(): DownloadCommitEntity =
        DownloadCommitEntity(
            itemID = itemID.toString(),
            externalAllocationKey = externalAllocationKey,
            sinkType = sinkType,
            targetDescriptor = targetDescriptor,
            stagingUriOrPath = appStagingPath,
            finalUri = finalUri,
            commitPhase = commitStage.name,
            phaseVersion = phaseVersion,
            verifiedSize = verifiedSize,
            verifiedHash = verifiedHash,
            providerUri = providerUri,
            errorClass = errorClass,
            errorMessage = errorMessage,
            providerUpdateCount = providerUpdateCount,
            expectedBytes = expectedBytes,
            actualBytes = actualBytes,
        )

    private fun DownloadCommitEntity.toRecord(): DownloadCommitJournalRecord =
        DownloadCommitJournalRecord(
            itemID = UUID.fromString(itemID),
            externalAllocationKey = externalAllocationKey,
            sinkType = sinkType,
            targetDescriptor = targetDescriptor,
            appStagingPath = stagingUriOrPath,
            providerUri = providerUri,
            finalUri = finalUri,
            commitStage = DownloadCommitJournalPhase.valueOf(commitPhase),
            phaseVersion = phaseVersion,
            verifiedSize = verifiedSize,
            verifiedHash = verifiedHash,
            errorClass = errorClass,
            errorMessage = errorMessage,
            providerUpdateCount = providerUpdateCount,
            expectedBytes = expectedBytes,
            actualBytes = actualBytes,
        )

    private fun DownloadedMediaJournalRecord.toEntity(): DownloadedMediaEntity =
        DownloadedMediaEntity(
            cameraID = cameraID,
            mediaKey = mediaKey,
            uri = uri,
            downloadedAtEpochMillis = downloadedAtEpochMillis,
            eligibleForCrossSessionHistory = eligibleForCrossSessionHistory,
        )

    private fun DownloadedMediaEntity.toRecord(): DownloadedMediaJournalRecord =
        DownloadedMediaJournalRecord(
            cameraID = cameraID,
            mediaKey = mediaKey,
            uri = uri,
            downloadedAtEpochMillis = downloadedAtEpochMillis,
            eligibleForCrossSessionHistory = eligibleForCrossSessionHistory,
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
