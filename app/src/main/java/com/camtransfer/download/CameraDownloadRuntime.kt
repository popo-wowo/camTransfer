package com.camtransfer.download

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.DownloadMediaGateway
import com.camtransfer.persistence.DownloadBatchJournalRecord
import com.camtransfer.persistence.DownloadBatchJournalState
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadCommitJournalRecord
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.DownloadedMediaJournalRecord
import com.camtransfer.persistence.RuntimeJournal
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.util.UUID
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class CameraDownloadRuntime(
    private val journal: RuntimeJournal,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidFactory: () -> UUID = UUID::randomUUID,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    private val sinkFactory: DownloadSinkFactory? = null,
) {
    private val executionMutex = Mutex()
    private val stopRequests = ConcurrentHashMap<UUID, DownloadStopDisposition>()
    private val _state = MutableStateFlow<DownloadRuntimeState>(DownloadRuntimeState.Idle)
    val state: StateFlow<DownloadRuntimeState> = _state.asStateFlow()
    private val _progress = MutableStateFlow<CameraDownloadProgress?>(null)
    val progress: StateFlow<CameraDownloadProgress?> = _progress.asStateFlow()

    suspend fun reconcileLocal(batchID: UUID, sink: DownloadSink): LocalDownloadReconcileResult =
        executionMutex.withLock {
            val batch = journal.downloadBatch(batchID) ?: return@withLock LocalDownloadReconcileResult.NoWork
            if (batch.state == DownloadBatchJournalState.COMPLETED) return@withLock LocalDownloadReconcileResult.Completed
            if (batch.state in TERMINAL_BATCH_STATES) return@withLock LocalDownloadReconcileResult.NoWork
            _progress.value = CameraDownloadProgress(batchID, batch.cameraID, null, emptyList())
            refreshProgress(batchID)
            val recovery = journal.runtimeRecovery()?.takeIf { it.activeBatchID == batchID }
            val recoveryContext = if (recovery?.lastSessionID != null) {
                CameraRuntimeTelemetryContext(
                    sessionID = CameraRuntimeCorrelationID.of(recovery.lastSessionID.toString()),
                    generation = recovery.lastGeneration,
                    executionState = CameraRuntimeExecutionState.RECOVERING,
                )
            } else {
                CameraRuntimeTelemetryContext.noSession(CameraRuntimeExecutionState.RECOVERING)
            }
            var cameraRequired = false
            journal.downloadItems(batchID).forEach { record ->
                if (record.state == DownloadItemJournalState.COMPLETED) return@forEach
                val commit = journal.downloadCommit(record.itemID) ?: run {
                    cameraRequired = true
                    return@forEach
                }
                val displayName = commit.targetDescriptor.substringAfterLast('/')
                val intent = DownloadSinkIntent(
                    itemID = record.itemID,
                    ordinal = record.ordinal,
                    externalAllocationKey = commit.externalAllocationKey,
                    displayName = displayName,
                    mimeType = MediaStoreCollectionPolicy.inferredMimeType(displayName),
                    relativePath = commit.targetDescriptor.substringBeforeLast('/', ""),
                    expectedBytes = commit.verifiedSize ?: 0L,
                    verifiedHash = commit.verifiedHash,
                    telemetryContext = recoveryContext,
                    telemetryCorrelations = CameraRuntimeCorrelationIDs(
                        batchID = CameraRuntimeCorrelationID.of(batchID.toString()),
                        submissionID = CameraRuntimeCorrelationID.of(batchID.toString()),
                        transferID = CameraRuntimeCorrelationID.of(record.itemID.toString()),
                    ),
                )
                when (val result = sink.reconcile(intent, commit.commitStage, commit.appStagingPath, commit.providerUri ?: commit.finalUri)) {
                    is DownloadReconciliation.AlreadyCommitted -> {
                        completeReconciledItem(batch.cameraID, record, commit, result.finalUri, intent)
                        sink.cleanupVerified(intent, commit.appStagingPath)
                    }
                    is DownloadReconciliation.ResumeLocal -> {
                        val allocation = requireNotNull(sink.resumeLocal(intent, result.stagingDescriptor, result.providerUri))
                        val committed = completeLocalCommit(record, allocation, commit)
                        recordDownloaded(batch.cameraID, record, committed.finalUri)
                        completeItem(intent, committed.verifiedSize)
                    }
                    DownloadReconciliation.Allocate,
                    is DownloadReconciliation.Adopt,
                    -> cameraRequired = true
                }
            }
            if (cameraRequired) LocalDownloadReconcileResult.CameraTransferRequired
            else {
                transitionBatch(batchID, DownloadBatchJournalState.COMPLETED)
                _state.value = DownloadRuntimeState.Completed(batchID)
                LocalDownloadReconcileResult.Completed
            }
        }

    suspend fun preflight(submission: CameraDownloadSubmission): DownloadSubmissionAdmission {
        return preflight(submission.attemptKind, submission.target.persistedBatchID)
    }

    suspend fun preflight(
        attemptKind: DownloadAttemptKind,
        persistedBatchID: UUID?,
        rejectionContext: CameraRuntimeTelemetryContext? = null,
        submissionID: UUID? = null,
        requestedCount: Int? = null,
    ): DownloadSubmissionAdmission {
        val recoverable = journal.findRecoverableBatch()
        val admission = when (attemptKind) {
            DownloadAttemptKind.NORMAL -> if (recoverable == null) {
                DownloadSubmissionAdmission.Accepted
            } else {
                DownloadSubmissionAdmission.RecoverableBatchExists(recoverable.batchID)
            }
            DownloadAttemptKind.RECOVERY -> {
                val requiredBatchID = requireNotNull(persistedBatchID)
                require(recoverable?.batchID == requiredBatchID) {
                    "recovery target does not match the persisted recoverable batch"
                }
                DownloadSubmissionAdmission.Accepted
            }
        }
        if (admission is DownloadSubmissionAdmission.RecoverableBatchExists &&
            rejectionContext != null && submissionID != null
        ) {
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = CameraRuntimeEvent.DOWNLOAD_SUBMISSION_REJECTED,
                    context = rejectionContext,
                    owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
                    evidence = CameraRuntimeLogEvidence(
                        outcome = CameraRuntimeOutcome.REJECTED,
                        requestedCount = requestedCount,
                    ),
                    correlations = CameraRuntimeCorrelationIDs(
                        submissionID = CameraRuntimeCorrelationID.of(submissionID.toString()),
                    ),
                ),
            )
        }
        return admission
    }

    suspend fun submit(
        gateway: DownloadMediaGateway,
        submission: CameraDownloadSubmission,
        hydratedMedia: List<CameraMediaReference>,
        sink: DownloadSink,
        onAccepted: suspend (UUID) -> Unit = {},
    ): UUID {
        when (val admission = preflight(submission)) {
            DownloadSubmissionAdmission.Accepted -> Unit
            is DownloadSubmissionAdmission.RecoverableBatchExists -> {
                telemetry.emitSafely(
                    submissionEvent(
                        CameraRuntimeEvent.DOWNLOAD_SUBMISSION_REJECTED,
                        gateway,
                        submission,
                        CameraRuntimeOutcome.REJECTED,
                    ),
                )
                throw DownloadSubmissionAdmissionException(admission)
            }
        }
        val target = submission.target
        require(target is CameraDownloadTarget.CameraSessionTarget) {
            "local commit target must use the local reconcile path"
        }
        require(target.fence.sessionID == gateway.identity.sessionID) {
            "download target belongs to a stale camera session"
        }
        require(target.fence.generation == gateway.identity.generation) {
            "download target belongs to a stale camera generation"
        }
        return when (submission.attemptKind) {
            DownloadAttemptKind.NORMAL -> {
                val resolvedItems = resolveRequests(gateway, submission, hydratedMedia)
                executeWithAttempt(
                    gateway = gateway,
                    request = DownloadBatchRequest(
                        batchID = submission.submissionID,
                        origin = submission.rootOrigin,
                        completionPolicy = submission.completionPolicy,
                        entitlementLeaseID = submission.entitlementLeaseID,
                        items = resolvedItems,
                    ),
                    attemptKind = submission.attemptKind,
                    sink = sink,
                    onAccepted = { acceptedBatchID ->
                        emitSubmissionAccepted(gateway, submission)
                        onAccepted(acceptedBatchID)
                    },
                )
            }
            DownloadAttemptKind.RECOVERY -> {
                val batchID = requireNotNull(target.persistedBatchID)
                try {
                    val resolvedItems = resolveRequests(gateway, submission, hydratedMedia)
                    val batch = requireNotNull(journal.downloadBatch(batchID)) {
                        "recovery batch no longer exists: $batchID"
                    }
                    require(batch.rootOrigin == submission.rootOrigin.name) {
                        "recovery root origin does not match persisted batch"
                    }
                    require(batch.completionPolicy == submission.completionPolicy.name) {
                        "recovery completion policy does not match persisted batch"
                    }
                    val pending = journal.downloadItems(batchID).filter { it.state != DownloadItemJournalState.COMPLETED }
                    val mediaByStableKey = pending.associate { record ->
                        val stableKey = requireNotNull(record.stableMediaKey) {
                            "session-only media cannot be recovered automatically"
                        }
                        val media = resolvedItems.map { it.media }.singleOrNull {
                            DownloadRecoveryPolicy.matchesStableIdentity(stableKey, it.identity) ||
                                DownloadRecoveryPolicy.matchesPathCandidate(stableKey, it.identity)
                        } ?: throw DownloadStableIdentityMismatchException(
                            "recoverable media is not present in the current catalog: $stableKey",
                        )
                        stableKey to media
                    }
                    resume(gateway, batch, mediaByStableKey, sink) { acceptedBatchID ->
                        emitSubmissionAccepted(gateway, submission)
                        onAccepted(acceptedBatchID)
                    }
                } catch (error: Throwable) {
                    if (CameraDownloadFailureClassifier.classify(error, failureCommitStage(batchID)) ==
                        CameraDownloadFailureDisposition.TERMINAL
                    ) {
                        failBatchTerminal(batchID)
                    }
                    throw error
                }
            }
        }
    }

    suspend fun execute(
        gateway: DownloadMediaGateway,
        request: DownloadBatchRequest,
        sink: DownloadSink,
        onAccepted: suspend (UUID) -> Unit = {},
    ): UUID = executeWithAttempt(gateway, request, DownloadAttemptKind.NORMAL, sink, onAccepted)

    private suspend fun executeWithAttempt(
        gateway: DownloadMediaGateway,
        request: DownloadBatchRequest,
        attemptKind: DownloadAttemptKind,
        sink: DownloadSink,
        onAccepted: suspend (UUID) -> Unit,
    ): UUID = executionMutex.withLock {
        validateRequest(gateway, request)
        val batchID = request.batchID ?: uuidFactory()
        val now = clock()
        val itemRecords = request.items.mapIndexed { ordinal, item ->
            val stableKey = DownloadRecoveryPolicy.stableMediaKey(item.media.identity)
            DownloadItemJournalRecord(
                itemID = uuidFactory(),
                batchID = batchID,
                ordinal = ordinal,
                batchMediaKey = stableKey ?: "session:${gateway.identity.sessionID}:${item.media.locator.objectHandle}",
                stableMediaKey = stableKey,
                identityStrength = item.media.identity.strength.name,
                transferMode = item.mode.name,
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
                rootOrigin = request.origin.name,
                attemptKind = attemptKind.name,
                completionPolicy = request.completionPolicy.name,
                entitlementLeaseID = request.entitlementLeaseID,
                state = DownloadBatchJournalState.QUEUED,
                stateVersion = 0,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            ),
            items = itemRecords,
        )
        _progress.value = CameraDownloadProgress(
            batchID, gateway.identity.cameraID, gateway.identity,
            request.items.zip(itemRecords).map { (item, record) -> CameraDownloadItemProgress(record, item.media) },
        )
        _state.value = DownloadRuntimeState.Queued(batchID)
        onAccepted(batchID)
        transitionBatch(batchID, DownloadBatchJournalState.ACTIVE)

        runBatch(
            gateway = gateway,
            batchID = batchID,
            items = request.items.zip(itemRecords),
            sink = sink,
        )
    }

    suspend fun resume(
        gateway: DownloadMediaGateway,
        batch: DownloadBatchJournalRecord,
        mediaByStableKey: Map<String, CameraMediaReference>,
        sink: DownloadSink,
        onAccepted: suspend (UUID) -> Unit = {},
    ): UUID = executionMutex.withLock {
        require(batch.cameraID == gateway.identity.cameraID) { "recovery camera identity does not match" }
        check(requireNotNull(journal.downloadBatch(batch.batchID)).state !in TERMINAL_BATCH_STATES) {
            "A terminal download batch cannot be resumed"
        }
        val records = journal.downloadItems(batch.batchID).filter { it.state != DownloadItemJournalState.COMPLETED }
        require(records.isNotEmpty()) { "recoverable batch has no items" }
        val requests = try {
            records.map { record ->
                val stableKey = requireNotNull(record.stableMediaKey) {
                    "session-only media cannot be recovered automatically"
                }
                val media = mediaByStableKey[stableKey] ?: throw DownloadStableIdentityMismatchException(
                    "recoverable media is not present in the current catalog: $stableKey",
                )
                require(media.locator.sessionID == gateway.identity.sessionID) { "recovery media locator is stale" }
                if (!DownloadRecoveryPolicy.matchesStableIdentity(stableKey, media.identity)) {
                    throw DownloadStableIdentityMismatchException(
                        "hydrated recovery media identity does not match persisted item: $stableKey",
                    )
                }
                DownloadItemRequest(media, DownloadTransferMode.valueOf(record.transferMode))
            }
        } catch (error: Throwable) {
            if (CameraDownloadFailureClassifier.classify(error, failureCommitStage(batch.batchID)) ==
                CameraDownloadFailureDisposition.TERMINAL
            ) {
                failBatchTerminal(batch.batchID)
            }
            throw error
        }
        val currentBatch = requireNotNull(journal.downloadBatch(batch.batchID))
        check(
            journal.beginDownloadBatchRecoveryAttempt(
                batchID = batch.batchID,
                expectedStateVersion = currentBatch.stateVersion,
                updatedAtEpochMillis = clock(),
            ),
        ) { "download batch changed while beginning recovery" }
        _progress.value = CameraDownloadProgress(
            batch.batchID, gateway.identity.cameraID, gateway.identity,
            requests.zip(records).map { (item, record) -> CameraDownloadItemProgress(record, item.media) },
        )
        refreshProgress(batch.batchID)
        _state.value = DownloadRuntimeState.Queued(batch.batchID)
        onAccepted(batch.batchID)
        transitionBatch(batch.batchID, DownloadBatchJournalState.ACTIVE)
        runBatch(gateway, batch.batchID, requests.zip(records), sink)
    }

    suspend fun requestStop(
        batchID: UUID,
        disposition: DownloadStopDisposition,
    ): Boolean {
        val batch = journal.downloadBatch(batchID) ?: return false
        if (batch.state in TERMINAL_BATCH_STATES) return false
        stopRequests[batchID] = disposition
        if (batch.state != DownloadBatchJournalState.STOPPING) {
            check(
                journal.compareAndSetDownloadBatchState(
                    batchID,
                    batch.stateVersion,
                    DownloadBatchJournalState.STOPPING,
                    clock(),
                ),
            ) { "download batch changed while requesting stop" }
        }
        _state.value = DownloadRuntimeState.Stopping(batchID)
        return true
    }

    suspend fun discard(batchID: UUID, sink: DownloadSink): Boolean = executionMutex.withLock {
        if (journal.findRecoverableBatch()?.batchID != batchID) return@withLock false
        val cleanup = journal.downloadItems(batchID).mapNotNull { item ->
            if (item.batchID != batchID || item.state in TERMINAL_ITEM_STATES) return@mapNotNull null
            val commit = journal.downloadCommit(item.itemID) ?: return@mapNotNull null
            if (commit.itemID != item.itemID || commit.sinkType != sink.sinkType.name ||
                commit.externalAllocationKey != "$batchID:${item.ordinal}" ||
                commit.commitStage >= DownloadCommitJournalPhase.COMMIT_PUBLISHED || commit.finalUri != null
            ) return@mapNotNull null
            val name = commit.targetDescriptor.substringAfterLast('/')
            val intent = DownloadSinkIntent(
                item.itemID, item.ordinal, commit.externalAllocationKey, name,
                MediaStoreCollectionPolicy.inferredMimeType(name), commit.targetDescriptor.substringBeforeLast('/', ""),
            )
            intent to commit
        }
        // The journal is authoritative. A stale confirmation must not delete any file.
        if (!journal.discardRecoverableBatch(batchID)) return@withLock false
        if (_progress.value?.batchID == batchID) {
            _progress.value = null
            _state.value = DownloadRuntimeState.Idle
        }
        stopRequests.remove(batchID)
        cleanup.forEach { (intent, commit) ->
            try {
                sink.discard(intent, commit.appStagingPath, commit.providerUri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Losing provider access cannot turn an explicitly discarded task back into a blocker.
            }
        }
        true
    }

    private suspend fun runBatch(
        gateway: DownloadMediaGateway,
        batchID: UUID,
        items: List<Pair<DownloadItemRequest, DownloadItemJournalRecord>>,
        sink: DownloadSink,
    ): UUID {
        try {
            items.forEach { (item, originalRecord) ->
                val record = checkNotNull(journal.downloadItem(originalRecord.itemID))
                if (record.state == DownloadItemJournalState.COMPLETED) return@forEach
                _state.value = DownloadRuntimeState.Active(batchID, record.ordinal)
                reconcileOrExecuteItem(gateway, item, record, sink)
            }
            transitionBatch(batchID, DownloadBatchJournalState.COMPLETED)
            stopRequests.remove(batchID)
            _state.value = DownloadRuntimeState.Completed(batchID)
            return batchID
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { finishStoppedBatch(batchID) }
            throw cancelled
        } catch (error: Throwable) {
            val disposition = CameraDownloadFailureClassifier.classify(error, failureCommitStage(batchID))
            val recoverable = disposition == CameraDownloadFailureDisposition.RECOVERABLE
            markItems(
                batchID,
                if (recoverable) DownloadItemJournalState.FAILED_RECOVERABLE else DownloadItemJournalState.FAILED_TERMINAL,
            )
            transitionBatch(
                batchID,
                if (recoverable) DownloadBatchJournalState.FAILED_RECOVERABLE else DownloadBatchJournalState.FAILED_TERMINAL,
            )
            stopRequests.remove(batchID)
            _state.value = DownloadRuntimeState.Failed(batchID, recoverable)
            throw error
        }
    }

    private suspend fun reconcileOrExecuteItem(
        gateway: DownloadMediaGateway,
        request: DownloadItemRequest,
        record: DownloadItemJournalRecord,
        sink: DownloadSink,
    ) {
        val intent = sinkIntent(gateway, record, request.media)
        val existingCommit = journal.downloadCommit(record.itemID)
        if (existingCommit != null) {
            val recoveryIntent = intent.copy(
                expectedBytes = existingCommit.verifiedSize ?: 0L,
                verifiedHash = existingCommit.verifiedHash,
            )
            when (
                val reconciliation = sink.reconcile(
                    recoveryIntent,
                    existingCommit.commitStage,
                    existingCommit.appStagingPath,
                    existingCommit.providerUri ?: existingCommit.finalUri,
                )
            ) {
                is DownloadReconciliation.AlreadyCommitted -> {
                    completeReconciledItem(gateway.identity.cameraID, record, existingCommit, reconciliation.finalUri, recoveryIntent)
                    sink.cleanupVerified(recoveryIntent, existingCommit.appStagingPath)
                    return
                }
                is DownloadReconciliation.ResumeLocal -> {
                    val allocation = requireNotNull(
                        sink.resumeLocal(recoveryIntent, reconciliation.stagingDescriptor, reconciliation.providerUri),
                    )
                    val committed = completeLocalCommit(record, allocation, existingCommit)
                    recordDownloaded(gateway, request.media, record, committed.finalUri)
                    completeItem(intent, committed.verifiedSize)
                    return
                }
                DownloadReconciliation.Allocate,
                is DownloadReconciliation.Adopt,
                -> {
                    check(existingCommit.externalAllocationKey == intent.externalAllocationKey &&
                        existingCommit.sinkType == sink.sinkType.name && existingCommit.finalUri == null &&
                        existingCommit.commitStage < DownloadCommitJournalPhase.COMMIT_PUBLISHED
                    ) { "Unverified download allocation cannot be replaced" }
                    sink.discard(intent, existingCommit.appStagingPath, existingCommit.providerUri)
                    check(journal.deleteDownloadCommit(record.itemID))
                }
            }
        }
        executeItem(gateway, request, checkNotNull(journal.downloadItem(record.itemID)), intent, sink)
    }

    private suspend fun executeItem(
        gateway: DownloadMediaGateway,
        request: DownloadItemRequest,
        record: DownloadItemJournalRecord,
        intent: DownloadSinkIntent,
        sink: DownloadSink,
    ) {
        transitionItem(record.itemID, DownloadItemJournalState.TRANSFERRING, 0)
        journal.persistDownloadCommit(
            DownloadCommitJournalRecord(
                itemID = record.itemID,
                externalAllocationKey = intent.externalAllocationKey,
                sinkType = sink.sinkType.name,
                targetDescriptor = "${intent.relativePath}/${intent.displayName}",
                appStagingPath = null,
                providerUri = null,
                finalUri = null,
                commitStage = DownloadCommitJournalPhase.INTENT_PERSISTED,
                phaseVersion = 0,
                verifiedSize = null,
                verifiedHash = null,
            ),
        )

        val allocation = sink.acquire(intent)
        var providerCommitted = false
        try {
            advanceCommit(record.itemID, DownloadCommitJournalPhase.STAGING_ALLOCATED, allocation.stagingDescriptor)
            val bytes = when (request.mode) {
                DownloadTransferMode.ORIGINAL -> gateway.writeOriginal(request.media, allocation)
                DownloadTransferMode.COMPRESSED -> gateway.writeCompressed(request.media, allocation)
            }
            currentCoroutineContext().ensureActive()
            if (bytes <= 0) throw IOException("Download returned no bytes")
            val hash = allocation.verifyStaging(bytes)
            transitionItem(record.itemID, DownloadItemJournalState.TRANSFERRING, bytes)
            advanceCommit(record.itemID, DownloadCommitJournalPhase.TRANSFER_VERIFIED, allocation.stagingDescriptor, verifiedSize = bytes, verifiedHash = hash)
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = CameraRuntimeEvent.DOWNLOAD_TRANSFER_VERIFIED,
                    context = telemetryContext(gateway.identity, CameraRuntimeExecutionState.DOWNLOADING),
                    owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
                    evidence = CameraRuntimeLogEvidence(
                        handle = request.media.locator.objectHandle,
                        outcome = CameraRuntimeOutcome.SUCCESS,
                        bytes = bytes,
                    ),
                    correlations = CameraRuntimeCorrelationIDs(
                        batchID = CameraRuntimeCorrelationID.of(record.batchID.toString()),
                        submissionID = CameraRuntimeCorrelationID.of(record.batchID.toString()),
                        transferID = CameraRuntimeCorrelationID.of(record.itemID.toString()),
                    ),
                ),
            )
            transitionItem(record.itemID, DownloadItemJournalState.COMMITTING, bytes)
            advanceCommit(record.itemID, DownloadCommitJournalPhase.COMMIT_STARTED, allocation.stagingDescriptor, verifiedSize = bytes)
            val providerUri = allocation.prepareProvider()
            advanceCommit(record.itemID, DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, allocation.stagingDescriptor, providerUri = providerUri, verifiedSize = bytes)
            allocation.copyToProvider()
            currentCoroutineContext().ensureActive()
            val committed = withContext(NonCancellable) {
                allocation.publishAndReadback(bytes).also { result ->
                    validateReadback(result, bytes, hash)
                    providerCommitted = true
                    advanceCommit(record.itemID, DownloadCommitJournalPhase.COMMIT_PUBLISHED, allocation.stagingDescriptor, result.finalUri, result.verifiedSize, result.finalUri, result.verifiedHash)
                    advanceCommit(record.itemID, DownloadCommitJournalPhase.READBACK_VERIFIED, allocation.stagingDescriptor, result.finalUri, result.verifiedSize, result.finalUri, result.verifiedHash)
                }
            }
            allocation.cleanupVerified()
            recordDownloaded(gateway, request.media, record, committed.finalUri)
            advanceCommit(
                record.itemID,
                DownloadCommitJournalPhase.COMPLETED,
                allocation.stagingDescriptor,
                committed.finalUri,
                committed.verifiedSize,
                committed.finalUri,
                committed.verifiedHash,
            )
            completeItem(intent, bytes)
        } catch (error: Throwable) {
            val evidence = error as? DownloadCommitException
            withContext(NonCancellable) {
                journal.recordDownloadCommitEvidence(
                    record.itemID,
                    error::class.java.name,
                    error.message,
                    evidence?.providerUpdateCount,
                    evidence?.expectedBytes ?: intent.expectedBytes,
                    evidence?.actualBytes,
                )
                val commitStage = journal.downloadCommit(record.itemID)?.commitStage
                val terminal = CameraDownloadFailureClassifier.classify(error, commitStage) ==
                    CameraDownloadFailureDisposition.TERMINAL
                val cancelled = stopRequests[record.batchID] == DownloadStopDisposition.CANCEL
                val verified = commitStage != null && commitStage >= DownloadCommitJournalPhase.TRANSFER_VERIFIED
                if (!providerCommitted && (cancelled || !verified || (terminal && error !is CancellationException))) {
                    runCatching { allocation.abort() }
                }
            }
            throw error
        }
    }

    private fun validateReadback(result: DownloadCommitResult, bytes: Long, hash: String?) {
        if (result.finalUri.isBlank() || bytes <= 0 || result.verifiedSize != bytes ||
            (hash != null && result.verifiedHash != hash)
        ) throw IOException("Downloaded media readback mismatch")
    }

    private suspend fun completeReconciledItem(
        cameraID: String,
        record: DownloadItemJournalRecord,
        commit: DownloadCommitJournalRecord,
        finalUri: String,
        intent: DownloadSinkIntent,
    ) {
        val size = requireNotNull(commit.verifiedSize)
        check(size > 0 && commit.commitStage >= DownloadCommitJournalPhase.TRANSFER_VERIFIED)
        var current = commit
        while (current.commitStage != DownloadCommitJournalPhase.COMPLETED) {
            val next = DownloadCommitJournalPhase.entries[current.commitStage.ordinal + 1]
            advanceCommit(record.itemID, next, current.appStagingPath, finalUri, size, finalUri, current.verifiedHash)
            current = checkNotNull(journal.downloadCommit(record.itemID))
        }
        recordDownloaded(cameraID, record, finalUri)
        completeItem(intent, size)
    }

    private suspend fun completeLocalCommit(
        record: DownloadItemJournalRecord,
        allocation: DownloadAllocation,
        commit: DownloadCommitJournalRecord,
    ): DownloadCommitResult {
        var current = commit
        val expectedCommitBytes = requireNotNull(commit.verifiedSize)
        check(expectedCommitBytes > 0 && commit.commitStage >= DownloadCommitJournalPhase.TRANSFER_VERIFIED)
        while (current.commitStage.ordinal < DownloadCommitJournalPhase.COMMIT_STARTED.ordinal) {
            val next = DownloadCommitJournalPhase.entries[current.commitStage.ordinal + 1]
            advanceCommit(
                record.itemID,
                next,
                allocation.stagingDescriptor,
                providerUri = current.providerUri,
                verifiedSize = expectedCommitBytes,
            )
            current = checkNotNull(journal.downloadCommit(record.itemID))
        }
        var providerUri = current.providerUri
        if (current.commitStage == DownloadCommitJournalPhase.COMMIT_STARTED) {
            providerUri = allocation.prepareProvider()
            advanceCommit(
                record.itemID,
                DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
                allocation.stagingDescriptor,
                providerUri = providerUri,
                verifiedSize = expectedCommitBytes,
            )
            current = checkNotNull(journal.downloadCommit(record.itemID))
        }
        if (current.commitStage == DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED) {
            allocation.copyToProvider()
        }
        currentCoroutineContext().ensureActive()
        val result = withContext(NonCancellable) {
            allocation.publishAndReadback(expectedCommitBytes).also { readback ->
                validateReadback(readback, expectedCommitBytes, commit.verifiedHash)
                current = checkNotNull(journal.downloadCommit(record.itemID))
                if (current.commitStage == DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED) {
                    advanceCommit(record.itemID, DownloadCommitJournalPhase.COMMIT_PUBLISHED, allocation.stagingDescriptor, readback.finalUri, readback.verifiedSize, readback.finalUri, readback.verifiedHash)
                    current = checkNotNull(journal.downloadCommit(record.itemID))
                }
                if (current.commitStage == DownloadCommitJournalPhase.COMMIT_PUBLISHED) {
                    advanceCommit(record.itemID, DownloadCommitJournalPhase.READBACK_VERIFIED, allocation.stagingDescriptor, readback.finalUri, readback.verifiedSize, readback.finalUri, readback.verifiedHash)
                }
            }
        }
        allocation.cleanupVerified()
        current = checkNotNull(journal.downloadCommit(record.itemID))
        if (current.commitStage == DownloadCommitJournalPhase.READBACK_VERIFIED) {
            advanceCommit(record.itemID, DownloadCommitJournalPhase.COMPLETED, allocation.stagingDescriptor, result.finalUri, result.verifiedSize, result.finalUri, result.verifiedHash)
        }
        return result
    }

    private suspend fun finishStoppedBatch(batchID: UUID) {
        val disposition = stopRequests.remove(batchID) ?: DownloadStopDisposition.PAUSE
        val itemState = when (disposition) {
            DownloadStopDisposition.PAUSE -> DownloadItemJournalState.PAUSED
            DownloadStopDisposition.CANCEL -> DownloadItemJournalState.CANCELLED
        }
        markItems(batchID, itemState)
        val batchState = when (disposition) {
            DownloadStopDisposition.PAUSE -> DownloadBatchJournalState.PAUSED
            DownloadStopDisposition.CANCEL -> DownloadBatchJournalState.CANCELLED
        }
        transitionBatch(batchID, batchState)
        _state.value = when (disposition) {
            DownloadStopDisposition.PAUSE -> DownloadRuntimeState.Paused(batchID)
            DownloadStopDisposition.CANCEL -> DownloadRuntimeState.Cancelled(batchID)
        }
    }

    private suspend fun markItems(batchID: UUID, state: DownloadItemJournalState) {
        journal.downloadItems(batchID).forEach { item ->
            if (item.state !in TERMINAL_ITEM_STATES) {
                journal.compareAndSetDownloadItemState(
                    item.itemID,
                    item.stateVersion,
                    state,
                    item.bytesTransferred,
                    clock(),
                )
            }
        }
        refreshProgress(batchID)
    }

    private suspend fun failBatchTerminal(batchID: UUID) {
        val batch = journal.downloadBatch(batchID) ?: return
        if (batch.state in TERMINAL_BATCH_STATES) return
        markItems(batchID, DownloadItemJournalState.FAILED_TERMINAL)
        transitionBatch(batchID, DownloadBatchJournalState.FAILED_TERMINAL)
        stopRequests.remove(batchID)
        _state.value = DownloadRuntimeState.Failed(batchID, recoverable = false)
    }

    private suspend fun failureCommitStage(batchID: UUID): DownloadCommitJournalPhase? =
        journal.downloadItems(batchID)
            .firstOrNull { it.state !in TERMINAL_ITEM_STATES }
            ?.let { journal.downloadCommit(it.itemID)?.commitStage }

    private suspend fun transitionBatch(batchID: UUID, state: DownloadBatchJournalState) {
        val current = checkNotNull(journal.downloadBatch(batchID))
        if (current.state == state) return
        check(journal.compareAndSetDownloadBatchState(batchID, current.stateVersion, state, clock())) {
            "download batch state changed concurrently: $batchID"
        }
    }

    private suspend fun completeItem(intent: DownloadSinkIntent, bytes: Long) {
        transitionItem(intent.itemID, DownloadItemJournalState.COMPLETED, bytes)
        val context = intent.telemetryContext ?: return
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = CameraRuntimeEvent.DOWNLOAD_ITEM_COMPLETED,
                context = context,
                owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
                evidence = CameraRuntimeLogEvidence(outcome = CameraRuntimeOutcome.SUCCESS, bytes = bytes),
                correlations = intent.telemetryCorrelations,
            ),
        )
    }

    private suspend fun transitionItem(itemID: UUID, state: DownloadItemJournalState, bytes: Long) {
        val current = checkNotNull(journal.downloadItem(itemID))
        if (current.state == state && current.bytesTransferred == bytes) return
        check(journal.compareAndSetDownloadItemState(itemID, current.stateVersion, state, bytes, clock())) {
            "download item state changed concurrently: $itemID"
        }
        refreshProgress(current.batchID)
    }

    // Publish journal-confirmed item states, including the durable URI only after readback.
    private suspend fun refreshProgress(batchID: UUID) {
        val current = _progress.value?.takeIf { it.batchID == batchID } ?: return
        val mediaByItem = current.items.associate { it.record.itemID to it.media }
        val items = journal.downloadItems(batchID).map { record ->
            CameraDownloadItemProgress(
                record = record,
                media = mediaByItem[record.itemID],
                finalUri = if (record.state == DownloadItemJournalState.COMPLETED) {
                    journal.downloadCommit(record.itemID)?.finalUri
                } else null,
            )
        }
        _progress.value = current.copy(items = items)
    }

    private suspend fun recordDownloaded(
        gateway: DownloadMediaGateway,
        media: CameraMediaReference,
        record: DownloadItemJournalRecord,
        uri: String,
    ) {
        recordDownloaded(gateway.identity.cameraID, record, uri)
    }

    private suspend fun recordDownloaded(
        cameraID: String,
        record: DownloadItemJournalRecord,
        uri: String,
    ) {
        journal.recordDownloadedMedia(
            DownloadedMediaJournalRecord(
                cameraID = cameraID,
                mediaKey = record.stableMediaKey ?: record.batchMediaKey,
                uri = uri,
                downloadedAtEpochMillis = clock(),
                eligibleForCrossSessionHistory = record.stableMediaKey != null,
            ),
        )
    }

    private suspend fun advanceCommit(
        itemID: UUID,
        phase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        providerUri: String? = null,
        verifiedSize: Long? = null,
        finalUri: String? = null,
        verifiedHash: String? = null,
    ) {
        val current = checkNotNull(journal.downloadCommit(itemID))
        check(
            journal.compareAndSetDownloadCommitPhase(
                itemID = itemID,
                expectedPhaseVersion = current.phaseVersion,
                newPhase = phase,
                appStagingPath = stagingDescriptor,
                providerUri = providerUri,
                finalUri = finalUri,
                verifiedSize = verifiedSize,
                verifiedHash = verifiedHash ?: current.verifiedHash,
            ),
        )
    }

    private fun validateRequest(gateway: DownloadMediaGateway, request: DownloadBatchRequest) {
        require(request.items.isNotEmpty()) { "download batch must not be empty" }
        require(request.entitlementLeaseID.isNotBlank()) { "download entitlement lease must not be blank" }
        require(request.items.all { it.media.identity.cameraID == gateway.identity.cameraID }) {
            "download batch contains media from another camera"
        }
        require(request.items.all { it.media.locator.sessionID == gateway.identity.sessionID }) {
            "download batch contains stale media locators"
        }
    }

    private fun resolveRequests(
        gateway: DownloadMediaGateway,
        submission: CameraDownloadSubmission,
        hydratedMedia: List<CameraMediaReference>,
    ): List<DownloadItemRequest> {
        val requests = submission.requests
        require(requests.size == hydratedMedia.size) {
            "hydrated media count does not match download submission"
        }
        return requests.zip(hydratedMedia).map { (request, media) ->
            require(media.identity.cameraID == gateway.identity.cameraID) {
                "hydrated download media belongs to another camera"
            }
            require(media.locator.sessionID == gateway.identity.sessionID) {
                "hydrated download media locator is stale"
            }
            val matches = when (submission.attemptKind) {
                DownloadAttemptKind.NORMAL -> request.locator == media.locator && request.identity == media.identity
                DownloadAttemptKind.RECOVERY -> DownloadRecoveryPolicy.matchesStableIdentity(
                    requireNotNull(DownloadRecoveryPolicy.stableMediaKey(request.identity)), media.identity,
                )
            }
            if (!matches) {
                throw DownloadStableIdentityMismatchException(
                    "hydrated download media identity does not match submission",
                )
            }
            DownloadItemRequest(media, request.mode)
        }
    }

    private fun sinkIntent(
        gateway: DownloadMediaGateway,
        record: DownloadItemJournalRecord,
        media: CameraMediaReference,
    ): DownloadSinkIntent {
        val target = sinkFactory?.targetForNew(media)
        return DownloadSinkIntent(
            itemID = record.itemID,
            ordinal = record.ordinal,
            externalAllocationKey = "${record.batchID}:${record.ordinal}",
            displayName = media.identity.filename,
            mimeType = MediaStoreCollectionPolicy.inferredMimeType(media.identity.filename),
            relativePath = target?.relativePath ?: MediaStoreCollectionPolicy.target(
                media.identity.filename,
                MediaStoreCollectionPolicy.inferredMimeType(media.identity.filename),
            ).relativePath,
            customTreeUri = target?.customTreeUri,
            expectedBytes = record.expectedBytes,
            telemetryContext = telemetryContext(gateway.identity, CameraRuntimeExecutionState.DOWNLOADING),
            telemetryCorrelations = CameraRuntimeCorrelationIDs(
                batchID = CameraRuntimeCorrelationID.of(record.batchID.toString()),
                submissionID = CameraRuntimeCorrelationID.of(record.batchID.toString()),
                transferID = CameraRuntimeCorrelationID.of(record.itemID.toString()),
            ),
        )
    }

    private fun emitSubmissionAccepted(
        gateway: DownloadMediaGateway,
        submission: CameraDownloadSubmission,
    ) {
        telemetry.emitSafely(
            submissionEvent(
                CameraRuntimeEvent.DOWNLOAD_SUBMISSION_ACCEPTED,
                gateway,
                submission,
                CameraRuntimeOutcome.ACCEPTED,
            ),
        )
    }

    private fun submissionEvent(
        event: CameraRuntimeEvent,
        gateway: DownloadMediaGateway,
        submission: CameraDownloadSubmission,
        outcome: CameraRuntimeOutcome,
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = telemetryContext(gateway.identity, CameraRuntimeExecutionState.DOWNLOAD_ADMITTING),
        owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
        evidence = CameraRuntimeLogEvidence(
            outcome = outcome,
            requestedCount = submission.requests.size,
        ),
        correlations = CameraRuntimeCorrelationIDs(
            submissionID = CameraRuntimeCorrelationID.of(submission.submissionID.toString()),
        ),
    )

    private fun telemetryContext(
        identity: com.camtransfer.runtime.CameraSessionIdentity,
        executionState: CameraRuntimeExecutionState,
    ) = CameraRuntimeTelemetryContext(
        sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
        generation = identity.generation,
        executionState = executionState,
    )

    private companion object {
        val TERMINAL_BATCH_STATES = setOf(
            DownloadBatchJournalState.COMPLETED,
            DownloadBatchJournalState.FAILED_TERMINAL,
            DownloadBatchJournalState.CANCELLED,
        )
        val TERMINAL_ITEM_STATES = setOf(
            DownloadItemJournalState.COMPLETED,
            DownloadItemJournalState.FAILED_TERMINAL,
            DownloadItemJournalState.CANCELLED,
        )
    }
}

enum class LocalDownloadReconcileResult {
    NoWork,
    Completed,
    CameraTransferRequired,
}
