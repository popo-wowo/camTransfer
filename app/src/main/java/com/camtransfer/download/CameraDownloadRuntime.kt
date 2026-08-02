package com.camtransfer.download

import com.camtransfer.media.DownloadMediaGateway
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.DownloadBatchJournalState
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadCommitJournalRecord
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.DownloadedMediaJournalRecord
import com.camtransfer.persistence.RuntimeJournal
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class CameraDownloadRuntime(
    private val journal: RuntimeJournal,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidFactory: () -> UUID = UUID::randomUUID,
) {
    private val executionMutex = Mutex()
    private val _state = MutableStateFlow<DownloadRuntimeState>(DownloadRuntimeState.Idle)
    val state: StateFlow<DownloadRuntimeState> = _state.asStateFlow()

    suspend fun execute(
        gateway: DownloadMediaGateway,
        request: DownloadBatchRequest,
        sink: DownloadSink,
    ): UUID = executionMutex.withLock {
        require(request.items.isNotEmpty()) { "download batch must not be empty" }
        require(request.entitlementLeaseID.isNotBlank()) { "download entitlement lease must not be blank" }
        require(request.items.all { it.media.identity.cameraID == gateway.identity.cameraID }) {
            "download batch contains media from another camera"
        }
        require(request.items.all { it.media.locator.sessionID == gateway.identity.sessionID }) {
            "download batch contains stale media locators"
        }

        val now = clock()
        val batchID = request.batchID ?: uuidFactory()
        val itemRecords = request.items.mapIndexed { ordinal, item ->
            val stableKey = DownloadRecoveryPolicy.stableMediaKey(item.media.identity)
            DownloadItemJournalRecord(
                itemID = uuidFactory(),
                batchID = batchID,
                ordinal = ordinal,
                batchMediaKey = stableKey ?: "session:${gateway.identity.sessionID}:${item.media.locator.objectHandle}",
                stableMediaKey = stableKey,
                identityStrength = item.media.identity.strength.name,
                state = DownloadItemJournalState.QUEUED,
                stateVersion = 0,
                bytesTransferred = 0,
                expectedBytes = item.media.identity.size,
                updatedAtEpochMillis = now,
            )
        }
        journal.createDownloadBatch(
            batch = DownloadBatchJournalRecord(
                batchID = batchID,
                cameraID = gateway.identity.cameraID,
                origin = request.origin.name,
                completionPolicy = request.completionPolicy.name,
                entitlementLeaseID = request.entitlementLeaseID,
                state = DownloadBatchJournalState.QUEUED,
                stateVersion = 0,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            ),
            items = itemRecords,
        )
        _state.value = DownloadRuntimeState.Queued(batchID)
        check(journal.compareAndSetDownloadBatchState(batchID, 0, DownloadBatchJournalState.ACTIVE, clock()))

        try {
            request.items.zip(itemRecords).forEach { (item, record) ->
                _state.value = DownloadRuntimeState.Active(batchID, record.ordinal)
                executeItem(gateway, item, record, sink)
            }
            check(journal.compareAndSetDownloadBatchState(batchID, 1, DownloadBatchJournalState.COMPLETED, clock()))
            _state.value = DownloadRuntimeState.Completed(batchID)
            batchID
        } catch (cancelled: CancellationException) {
            journal.compareAndSetDownloadBatchState(batchID, 1, DownloadBatchJournalState.PAUSED, clock())
            _state.value = DownloadRuntimeState.Paused(batchID)
            throw cancelled
        } catch (error: Throwable) {
            journal.compareAndSetDownloadBatchState(
                batchID,
                1,
                DownloadBatchJournalState.FAILED_RECOVERABLE,
                clock(),
            )
            _state.value = DownloadRuntimeState.Failed(batchID, recoverable = true)
            throw error
        }
    }

    private suspend fun executeItem(
        gateway: DownloadMediaGateway,
        request: DownloadItemRequest,
        record: DownloadItemJournalRecord,
        sink: DownloadSink,
    ) {
        check(journal.compareAndSetDownloadItemState(
            record.itemID, 0, DownloadItemJournalState.TRANSFERRING, 0, clock(),
        ))
        val intent = DownloadSinkIntent(
            itemID = record.itemID,
            ordinal = record.ordinal,
            externalAllocationKey = "${record.batchID}:${record.ordinal}",
            displayName = request.media.identity.filename,
            mimeType = mimeType(request.media.identity.filename),
            relativePath = "Pictures/CamTransfer",
        )
        journal.persistDownloadCommit(
            DownloadCommitJournalRecord(
                itemID = record.itemID,
                externalAllocationKey = intent.externalAllocationKey,
                sinkType = sink.sinkType.name,
                targetDescriptor = "${intent.relativePath}/${intent.displayName}",
                stagingUriOrPath = null,
                finalUri = null,
                phase = DownloadCommitJournalPhase.INTENT_PERSISTED,
                phaseVersion = 0,
                verifiedSize = null,
                verifiedHash = null,
            ),
        )

        val allocation = sink.acquire(intent)
        advanceCommit(record.itemID, DownloadCommitJournalPhase.SINK_ALLOCATED, allocation.stagingDescriptor)
        val bytes = when (request.mode) {
            DownloadTransferMode.ORIGINAL -> gateway.writeOriginal(request.media, allocation)
            DownloadTransferMode.COMPRESSED -> gateway.writeCompressed(request.media, allocation)
        }
        check(journal.compareAndSetDownloadItemState(
            record.itemID, 1, DownloadItemJournalState.TRANSFERRING, bytes, clock(),
        ))
        advanceCommit(record.itemID, DownloadCommitJournalPhase.BYTES_COMPLETE, allocation.stagingDescriptor, bytes)
        check(journal.compareAndSetDownloadItemState(
            record.itemID, 2, DownloadItemJournalState.COMMITTING, bytes, clock(),
        ))
        advanceCommit(record.itemID, DownloadCommitJournalPhase.COMMIT_STARTED, allocation.stagingDescriptor, bytes)
        val committed = allocation.commit(bytes)
        advanceCommit(
            record.itemID,
            DownloadCommitJournalPhase.PROVIDER_COMMITTED,
            allocation.stagingDescriptor,
            committed.verifiedSize,
            committed.finalUri,
            committed.verifiedHash,
        )
        journal.recordDownloadedMedia(
            DownloadedMediaJournalRecord(
                cameraID = gateway.identity.cameraID,
                mediaKey = record.stableMediaKey ?: record.batchMediaKey,
                uri = committed.finalUri,
                downloadedAtEpochMillis = clock(),
                eligibleForCrossSessionHistory = record.stableMediaKey != null,
            ),
        )
        advanceCommit(
            record.itemID,
            DownloadCommitJournalPhase.COMPLETED,
            allocation.stagingDescriptor,
            committed.verifiedSize,
            committed.finalUri,
            committed.verifiedHash,
        )
        check(journal.compareAndSetDownloadItemState(
            record.itemID, 3, DownloadItemJournalState.COMPLETED, bytes, clock(),
        ))
    }

    private suspend fun advanceCommit(
        itemID: UUID,
        phase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        verifiedSize: Long? = null,
        finalUri: String? = null,
        verifiedHash: String? = null,
    ) {
        val current = checkNotNull(journal.downloadCommit(itemID))
        check(journal.compareAndSetDownloadCommitPhase(
            itemID = itemID,
            expectedPhaseVersion = current.phaseVersion,
            newPhase = phase,
            stagingUriOrPath = stagingDescriptor,
            finalUri = finalUri,
            verifiedSize = verifiedSize,
            verifiedHash = verifiedHash,
        ))
    }

    private fun mimeType(filename: String): String = when (filename.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "heif", "heic" -> "image/heif"
        "mov" -> "video/quicktime"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }
}
