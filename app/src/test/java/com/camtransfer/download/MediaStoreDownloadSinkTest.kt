package com.camtransfer.download

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.DownloadMediaGateway
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.DownloadBatchJournalState
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class MediaStoreDownloadSinkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun actualMediaStoreAllocationEmitsStartedPublishedAndReadbackWithDownloadContext() = runBlocking {
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val provider = FakeMediaStoreProvider()
        val allocation = sink(provider, telemetry).acquire(intent(withTelemetry = true))
        allocation.withOutputStream { it.write(BYTES) }
        assertTrue(telemetry.events.isEmpty())

        allocation.commit(3)

        assertEquals(
            listOf(
                CameraRuntimeEvent.MEDIA_STORE_STARTED,
                CameraRuntimeEvent.MEDIA_STORE_PUBLISHED,
                CameraRuntimeEvent.MEDIA_STORE_READBACK_VERIFIED,
            ),
            telemetry.events.map { it.event },
        )
        telemetry.events.forEach { event ->
            assertEquals("session-a", event.context.sessionID.value)
            assertEquals(7L, event.context.generation)
            assertEquals("submission-a", event.correlations.submissionID?.value)
            assertEquals(3L, event.evidence.bytes)
        }
    }

    @Test
    fun mediaStoreFailureIsObservedButTelemetrySinkFailureNeverChangesCommitControlFlow() = runBlocking {
        val provider = FakeMediaStoreProvider(updateCount = 0)
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val allocation = sink(provider, telemetry).acquire(intent(withTelemetry = true))
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertTrue(runCatching { allocation.publishAndReadback(3) }.isFailure)
        assertEquals(1, telemetry.events(CameraRuntimeEvent.MEDIA_STORE_FAILED).size)

        val successful = sink(
            FakeMediaStoreProvider(),
            com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink { error("telemetry unavailable") },
        ).acquire(intent(withTelemetry = true))
        successful.withOutputStream { it.write(BYTES) }
        assertEquals(3L, successful.commit(3).verifiedSize)
    }

    @Test
    fun reconcileQueryFailureEmitsTypedFailureAndPreservesOriginalException() = runBlocking {
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val original = IllegalStateException("query unavailable")

        val failure = runCatching {
            sink(FakeMediaStoreProvider(findFailure = original), telemetry).reconcile(
                intent(withTelemetry = true),
                DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
                stagingDescriptor = null,
                finalUri = PROVIDER_URI,
            )
        }.exceptionOrNull()

        assertTrue(failure === original)
        val event = telemetry.events(CameraRuntimeEvent.MEDIA_STORE_FAILED).single()
        assertEquals("RECONCILE_QUERY", event.evidence.errorType?.value)
    }

    @Test
    fun insertExceptionPreservesCompleteAppStagingAndEvidence() = runBlocking {
        val provider = FakeMediaStoreProvider(insertFailure = SecurityException("denied"))
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }

        val failure = runCatching { allocation.prepareProvider() }.exceptionOrNull() as DownloadCommitException

        assertEquals(DownloadCommitJournalPhase.COMMIT_STARTED, failure.commitStage)
        assertEquals(3L, failure.actualBytes)
        assertTrue(File(allocation.stagingDescriptor).isFile)
    }

    @Test
    fun providerUriExistsBeforeCancellableCopyAndVerifiedCleanup() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }

        assertEquals(PROVIDER_URI, allocation.prepareProvider())
        assertEquals(0, provider.output.size())
        allocation.copyToProvider()
        val result = allocation.publishAndReadback(3)

        assertEquals(BYTES.toList(), provider.output.toByteArray().toList())
        assertEquals(PROVIDER_URI, result.finalUri)
        assertTrue(File(allocation.stagingDescriptor).exists())
        allocation.cleanupVerified()
        assertFalse(File(allocation.stagingDescriptor).exists())
    }

    @Test
    fun updateCountZeroIsRecoverableEvidenceAndKeepsStaging() = runBlocking {
        val provider = FakeMediaStoreProvider(updateCount = 0)
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        val failure = runCatching { allocation.publishAndReadback(3) }.exceptionOrNull() as DownloadCommitException

        assertEquals(0, failure.providerUpdateCount)
        assertEquals(DownloadCommitJournalPhase.COMMIT_PUBLISHED, failure.commitStage)
        assertTrue(File(allocation.stagingDescriptor).exists())
    }

    @Test
    fun providerUpdateAndReadbackExceptionsAreClassifiedAtTheirBoundary() = runBlocking {
        val updateAllocation = preparedAllocation(FakeMediaStoreProvider(publishFailure = SecurityException("update denied")))
        val updateFailure = runCatching { updateAllocation.publishAndReadback(3) }.exceptionOrNull() as DownloadCommitException
        assertEquals(DownloadCommitJournalPhase.COMMIT_PUBLISHED, updateFailure.commitStage)

        val readAllocation = preparedAllocation(FakeMediaStoreProvider(readFailure = IllegalStateException("query failed")))
        val readFailure = runCatching { readAllocation.publishAndReadback(3) }.exceptionOrNull() as DownloadCommitException
        assertEquals(DownloadCommitJournalPhase.READBACK_VERIFIED, readFailure.commitStage)
        assertTrue(File(readAllocation.stagingDescriptor).exists())
    }

    @Test
    fun readbackRejectsPendingSizeMimeAndNameMismatches() = runBlocking {
        val invalidRows = listOf(
            MediaStoreRow(Uri.parse(PROVIDER_URI), "DSCF0001.RAF", "image/x-fuji-raf", true, 3),
            MediaStoreRow(Uri.parse(PROVIDER_URI), "DSCF0001.RAF", "image/x-fuji-raf", false, 2),
            MediaStoreRow(Uri.parse(PROVIDER_URI), "DSCF0001.RAF", "application/octet-stream", false, 3),
            MediaStoreRow(Uri.parse(PROVIDER_URI), "OTHER.RAF", "image/x-fuji-raf", false, 3),
        )
        invalidRows.forEach { row ->
            val allocation = sink(FakeMediaStoreProvider(readback = row)).acquire(intent())
            allocation.withOutputStream { it.write(BYTES) }
            allocation.prepareProvider()
            allocation.copyToProvider()

            val failure = runCatching { allocation.publishAndReadback(3) }.exceptionOrNull() as DownloadCommitException
            assertEquals(DownloadCommitJournalPhase.READBACK_VERIFIED, failure.commitStage)
            assertTrue(File(allocation.stagingDescriptor).exists())
        }
    }

    @Test
    fun normalizedMimeAndDisplayNameAreAccepted() = runBlocking {
        val row = MediaStoreRow(Uri.parse(PROVIDER_URI), " DSCF0001.RAF ", "IMAGE/X-FUJI-RAF", false, 3)
        val allocation = sink(FakeMediaStoreProvider(readback = row)).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertEquals(3, allocation.publishAndReadback(3).verifiedSize)
    }

    @Test
    fun mediaStoreProviderCollisionSuffixIsAcceptedAfterPublish() = runBlocking {
        val row = MediaStoreRow(
            Uri.parse(PROVIDER_URI),
            "DSCF0001 (4).RAF",
            "image/x-fuji-raf",
            false,
            3,
        )
        val allocation = sink(FakeMediaStoreProvider(readback = row)).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertEquals(3, allocation.publishAndReadback(3).verifiedSize)
    }

    @Test
    fun mediaStoreHeifProviderExtensionIsAcceptedAfterPublish() = runBlocking {
        val heifIntent = intent().copy(
            displayName = "DSCF8128.HEIC",
            mimeType = "image/heif",
        )
        val row = MediaStoreRow(
            Uri.parse(PROVIDER_URI),
            "DSCF8128.HEIC.heif",
            "image/heif",
            false,
            3,
        )
        val allocation = sink(FakeMediaStoreProvider(readback = row)).acquire(heifIntent)
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertEquals(3, allocation.publishAndReadback(3).verifiedSize)
    }

    @Test
    fun mediaStoreHeifProviderMimeAliasIsAcceptedAfterPublish() = runBlocking {
        val heifIntent = intent().copy(displayName = "DSCF8128.HEIC", mimeType = "image/heif")
        val row = MediaStoreRow(
            Uri.parse(PROVIDER_URI),
            "DSCF8128.HEIC.heif",
            "image/heic",
            false,
            3,
        )
        val allocation = sink(FakeMediaStoreProvider(readback = row)).acquire(heifIntent)
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertEquals(3, allocation.publishAndReadback(3).verifiedSize)
    }

    @Test
    fun mediaStoreReadbackRetriesTransientProviderMetadataBeforeFailing() = runBlocking {
        val valid = MediaStoreRow(
            Uri.parse(PROVIDER_URI),
            "DSCF0001 (1).RAF",
            "image/x-fuji-raf",
            false,
            3,
        )
        val provider = FakeMediaStoreProvider(
            readbackSequence = ArrayDeque(
                listOf(
                    valid.copy(displayName = ".camtransfer-batch-a-0-DSCF0001.RAF.part"),
                    valid,
                ),
            ),
        )
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        allocation.copyToProvider()

        assertEquals(3, allocation.publishAndReadback(3).verifiedSize)
        assertEquals(2, provider.readCount)
    }

    @Test
    fun abortAfterCancelledCopyDeletesPendingRowPartialBytesAndAppStagingIdempotently() = runBlocking {
        val provider = FakeMediaStoreProvider(copyFailure = CancellationException("cancelled"))
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }

        assertEquals(PROVIDER_URI, allocation.prepareProvider())
        assertTrue(runCatching { allocation.copyToProvider() }.exceptionOrNull() is CancellationException)
        assertTrue(File(allocation.stagingDescriptor).exists())
        assertEquals(PROVIDER_URI, provider.insertedUri)

        allocation.abort()
        allocation.abort()

        assertFalse(File(allocation.stagingDescriptor).exists())
        assertTrue(provider.deleted)
        assertEquals(0, provider.output.size())
        assertEquals(1, provider.deleteCount)
    }

    @Test
    fun abortNeverDeletesReadbackVerifiedProviderEvidence() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val allocation = preparedAllocation(provider)

        allocation.publishAndReadback(3)
        allocation.abort()

        assertFalse(provider.deleted)
        assertEquals(BYTES.toList(), provider.output.toByteArray().toList())
    }

    @Test
    fun runtimeCancelDuringProviderCopyLeavesCancelledBatchWithoutPendingRow() =
        interruptProviderCopy(DownloadStopDisposition.CANCEL)

    @Test
    fun runtimePauseDuringProviderCopyResumesByHashWithoutCameraOrSecondAllocation() =
        interruptProviderCopy(DownloadStopDisposition.PAUSE)

    private fun interruptProviderCopy(stop: DownloadStopDisposition) = runBlocking {
        val firstProviderWrite = CompletableDeferred<Unit>()
        val provider = FakeMediaStoreProvider(
            writeDelayMillis = 2,
            firstProviderWrite = firstProviderWrite,
            readback = MediaStoreRow(Uri.parse(PROVIDER_URI), "DSCF0001.RAF", "image/x-fuji-raf", false, 512 * 1024),
        )
        val database = Room.inMemoryDatabaseBuilder(context, CamTransferDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val runtimeJournal = RoomRuntimeJournal(database)
        val identity = CameraSessionIdentity(
            UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 1,
        )
        val selected = CameraMediaReference(
            CameraMediaIdentity(
                "camera-a", "storage-a", null, "dcim/100_fuji", 0x3801,
                512 * 1024, "20260815T100000", "DSCF0001.RAF", CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
            ),
            CameraMediaLocator(identity.sessionID, 1, 1),
        )
        val runtime = CameraDownloadRuntime(runtimeJournal)
        val batchID = UUID.randomUUID()
        val job = launch(Dispatchers.Default) {
            runtime.execute(
                gateway = object : DownloadMediaGateway {
                    override val identity = identity
                    override val capabilities = CameraMediaCapabilities.wifiPtpDefaults()
                    override suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long =
                        sink.withOutputStream { output ->
                            val bytes = ByteArray(512 * 1024) { 1 }
                            output.write(bytes)
                            bytes.size.toLong()
                        }
                    override suspend fun writeCompressed(media: CameraMediaReference, sink: CameraDownloadSink): Long =
                        writeOriginal(media, sink)
                },
                request = DownloadBatchRequest(
                    batchID = batchID,
                    origin = DownloadBatchOrigin.GALLERY_MANUAL,
                    completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                    entitlementLeaseID = "cancel-copy",
                    items = listOf(DownloadItemRequest(selected, DownloadTransferMode.ORIGINAL)),
                ),
                sink = sink(provider),
            )
        }
        firstProviderWrite.await()

        assertTrue(runtime.requestStop(batchID, stop))
        job.cancelAndJoin()

        val restarted = CameraDownloadRuntime(runtimeJournal)
        if (stop == DownloadStopDisposition.CANCEL) {
            assertEquals(DownloadBatchJournalState.CANCELLED, runtimeJournal.downloadBatch(batchID)?.state)
            assertEquals(DownloadItemJournalState.CANCELLED, runtimeJournal.downloadItems(batchID).single().state)
            assertTrue(provider.deleted)
            assertFalse(provider.pending)
            assertEquals(0, provider.output.size())
            assertEquals(LocalDownloadReconcileResult.NoWork, restarted.reconcileLocal(batchID, sink(provider)))
        } else {
            assertEquals(DownloadBatchJournalState.PAUSED, runtimeJournal.downloadBatch(batchID)?.state)
            assertTrue(provider.pending)
            assertFalse(provider.deleted)
            assertEquals(LocalDownloadReconcileResult.Completed, restarted.reconcileLocal(batchID, sink(provider)))
            assertEquals(DownloadBatchJournalState.COMPLETED, runtimeJournal.downloadBatch(batchID)?.state)
            assertFalse(provider.pending)
            assertEquals(512 * 1024, provider.output.size())
            assertEquals(1, provider.insertCount)
            assertEquals(1, provider.publishCount)
        }
        database.close()
    }

    @Test
    fun sameLengthUnverifiedStagingCannotBePublishedAfterRestart() = runBlocking {
        val sink = sink(FakeMediaStoreProvider())
        val staged = sink.acquire(intent())
        staged.withOutputStream { it.write(BYTES) }
        assertEquals(
            DownloadReconciliation.Allocate,
            sink.reconcile(intent(), DownloadCommitJournalPhase.STAGING_ALLOCATED, staged.stagingDescriptor, null),
        )
    }

    @Test
    fun damagedStagingDoesNotReachPublicMedia() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        File(allocation.stagingDescriptor).writeBytes(byteArrayOf(1, 2, 4))
        assertTrue(runCatching { allocation.commit(3) }.isFailure)
        assertTrue(provider.pending)
    }

    @Test
    fun alreadyPublishedRowIsNeverReusedAsWritableStaging() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val sink = sink(provider)
        val staged = sink.acquire(intent())
        staged.withOutputStream { it.write(BYTES) }
        val result = runCatching {
            sink.reconcile(intent().copy(expectedBytes = 4), DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
                staged.stagingDescriptor, PROVIDER_URI)
        }
        assertTrue(result.isFailure)
        assertFalse(provider.deleted)
    }

    @Test
    fun pendingOwnershipIsCheckedAtRecoveryAndAgainBeforeOpeningTheTruncatingStream() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val sink = sink(provider)
        val request = intent()
        val allocation = sink.acquire(request)
        allocation.withOutputStream { it.write(BYTES) }
        val verified = request.copy(verifiedHash = allocation.verifyStaging(3))
        val uri = allocation.prepareProvider()
        val row = requireNotNull(provider.pendingRow)
        val path = allocation.stagingDescriptor
        val phase = DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED
        assertEquals(DownloadReconciliation.ResumeLocal(path, uri), sink.reconcile(verified, phase, path, uri))
        val resumed = sink.resumeLocal(verified, path, uri)
        val existing = byteArrayOf(9, 8, 7)
        provider.output.write(existing)
        for (invalid in listOf(
            null,
            row.copy(ownedByApp = false),
            row.copy(pending = false),
            row.copy(displayName = row.displayName + "-other"),
            row.copy(displayName = ".camtransfer-batch-a-0-unrelated.RAF.part"),
            row.copy(uri = Uri.parse("$uri-other")),
        )) {
            provider.pendingRow = invalid
            assertTrue(runCatching { sink.reconcile(verified, phase, path, uri) }.isFailure)
            assertTrue(runCatching { resumed.copyToProvider() }.isFailure)
        }
        val foreignUri = "content://media/external_primary/video/media/1"
        provider.pendingRow = row.copy(uri = Uri.parse(foreignUri))
        assertTrue(runCatching { sink.resumeLocal(verified, path, foreignUri).copyToProvider() }.isFailure)
        assertEquals(0, provider.openCount)
        assertEquals(0, provider.publishCount)
        assertEquals(1, provider.insertCount)
        assertEquals(existing.toList(), provider.output.toByteArray().toList())
    }

    @Test
    fun publicationRequiresTheSameOwnedPendingRowAsTheVerifiedCopy() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val allocation = preparedAllocation(provider)
        val row = requireNotNull(provider.pendingRow)
        for (invalid in listOf(
            row.copy(ownedByApp = false), row.copy(pending = false), row.copy(displayName = "other"),
        )) {
            provider.pendingRow = invalid
            val error = runCatching { allocation.publishAndReadback(3) }.exceptionOrNull()
            assertTrue(error is DownloadCommitException && error.providerUpdateCount == 0)
        }
        assertEquals(0, provider.publishCount)
        assertTrue(File(allocation.stagingDescriptor).exists())
    }

    @Test
    fun pendingNameUsesSafeCharactersAndOnlyAcceptsKnownProviderExtensionsOrExactLegacyNames() = runBlocking {
        shadowOf(MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("raf", "image/x-fuji-raf")
        val request = intent().copy(externalAllocationKey = "${UUID.randomUUID()}:0")
        val name = MediaStorePending.name(request)
        assertTrue(name.matches(Regex("[A-Za-z0-9-]+")))
        val legacy = ".camtransfer-${request.externalAllocationKey}-${request.displayName}.part"
        for (pendingName in listOf("$name.raf", legacy)) {
            val provider = FakeMediaStoreProvider()
            val sink = sink(provider)
            val allocation = sink.acquire(request)
            allocation.withOutputStream { it.write(BYTES) }
            val verified = request.copy(verifiedHash = allocation.verifyStaging(3))
            val uri = allocation.prepareProvider()
            provider.pendingRow = requireNotNull(provider.pendingRow).copy(displayName = pendingName)
            val path = allocation.stagingDescriptor
            assertEquals(
                DownloadReconciliation.ResumeLocal(path, uri),
                sink.reconcile(verified, DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, path, uri),
            )
            assertEquals(uri, sink.resumeLocal(verified, path, uri).commit(3).finalUri)
            assertEquals(1, provider.insertCount)
        }
    }

    @Test
    fun legacyPublishedRowWithoutDigestCannotCountAsVerifiedOrBeRemoved() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val telemetry = RecordingCameraRuntimeTelemetrySink()
        val sink = sink(provider, telemetry)
        val request = intent(withTelemetry = true)
        val allocation = sink.acquire(request)
        allocation.withOutputStream { it.write(BYTES) }
        allocation.commit(3)
        val verifiedBefore = telemetry.events(CameraRuntimeEvent.MEDIA_STORE_READBACK_VERIFIED).size
        for (hash in listOf(null, "")) {
            val failure = runCatching {
                sink.reconcile(request.copy(verifiedHash = hash), DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
                    allocation.stagingDescriptor, PROVIDER_URI)
            }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
        }
        assertEquals(verifiedBefore, telemetry.events(CameraRuntimeEvent.MEDIA_STORE_READBACK_VERIFIED).size)
        assertTrue(File(allocation.stagingDescriptor).isFile)
        sink.discard(request, allocation.stagingDescriptor, PROVIDER_URI)
        assertFalse(provider.deleted)
        assertEquals(BYTES.toList(), provider.output.toByteArray().toList())
        assertEquals(1, provider.insertCount)
        assertEquals(1, provider.publishCount)
    }

    @Test
    fun discardCannotFollowAnUnrelatedPathOrGuessAnUnrecordedProviderUri() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val sink = sink(provider)
        val owned = intent()
        val other = owned.copy(externalAllocationKey = "batch-b-0")
        val first = sink.acquire(owned)
        val second = sink.acquire(other)
        first.withOutputStream { it.write(BYTES) }
        second.withOutputStream { it.write(BYTES) }
        val uri = first.prepareProvider()
        val foreign = File(context.filesDir, "unrelated.staging").apply { writeBytes(BYTES) }
        try {
            sink.discard(owned, foreign.path, uri)
            sink.discard(owned, second.stagingDescriptor, uri)
            sink.cleanupVerified(owned, second.stagingDescriptor)
            assertTrue(foreign.isFile)
            assertTrue(File(second.stagingDescriptor).isFile)
            assertFalse(provider.deleted)
            sink.discard(other, second.stagingDescriptor, uri)
            assertFalse(provider.deleted)
            sink.discard(owned, first.stagingDescriptor, null)
            assertFalse(provider.deleted)
            assertFalse(File(first.stagingDescriptor).exists())
            sink.discard(owned, first.stagingDescriptor, uri)
            assertTrue(provider.deleted)
            assertEquals(1, provider.deleteCount)
        } finally {
            foreign.delete()
        }
    }

    @Test
    fun restartChecksBothPrivateAndPublishedContentAgainstVerifiedHash() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val sink = sink(provider)
        val intent = intent()
        val allocation = sink.acquire(intent)
        allocation.withOutputStream { it.write(BYTES) }
        val verified = intent.copy(verifiedHash = allocation.verifyStaging(3))
        val staging = allocation.stagingDescriptor
        assertEquals(
            DownloadReconciliation.ResumeLocal(staging, null),
            sink.reconcile(verified, DownloadCommitJournalPhase.TRANSFER_VERIFIED, staging, null),
        )
        val resumed = sink.resumeLocal(verified, staging, null)
        assertEquals(verified.verifiedHash, resumed.commit(3).verifiedHash)
        assertEquals(
            DownloadReconciliation.AlreadyCommitted(PROVIDER_URI),
            sink.reconcile(verified, DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, staging, PROVIDER_URI),
        )
        provider.output.reset()
        provider.output.write(byteArrayOf(3, 2, 1))
        assertTrue(runCatching {
            sink.reconcile(verified, DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED, staging, PROVIDER_URI)
        }.isFailure)
        assertFalse(provider.deleted)
    }

    @Test
    fun replacedBytesAndWrongUriCannotPassReadbackWithMatchingMetadata() = runBlocking {
        for (wrongUri in listOf(false, true)) {
            val provider = FakeMediaStoreProvider(readback = MediaStoreRow(
                Uri.parse(if (wrongUri) "$PROVIDER_URI-other" else PROVIDER_URI),
                "DSCF0001.RAF", "image/x-fuji-raf", false, 3,
            ))
            val allocation = sink(provider).acquire(intent())
            allocation.withOutputStream { it.write(BYTES) }
            allocation.prepareProvider()
            allocation.copyToProvider()
            if (!wrongUri) {
                provider.output.reset()
                provider.output.write(byteArrayOf(3, 2, 1))
            }
            val error = runCatching { allocation.publishAndReadback(3) }.exceptionOrNull()
            assertTrue(error is DownloadCommitException)
            assertTrue(File(allocation.stagingDescriptor).exists())
            assertFalse(provider.deleted)
        }
    }

    @Test
    fun unverifiedPendingMediaCannotBePublished() = runBlocking {
        val provider = FakeMediaStoreProvider()
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }
        allocation.prepareProvider()
        assertTrue(runCatching { allocation.publishAndReadback(3) }.isFailure)
        assertTrue(provider.pending)
    }

    private fun sink(
        provider: MediaStoreProvider,
        telemetry: com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink =
            com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink.NONE,
    ) = MediaStoreDownloadSink(AppDownloadStagingStore(context), provider, telemetry)

    private suspend fun preparedAllocation(provider: MediaStoreProvider): DownloadAllocation =
        sink(provider).acquire(intent()).also { allocation ->
            allocation.withOutputStream { it.write(BYTES) }
            allocation.prepareProvider()
            allocation.copyToProvider()
        }

    private fun intent(withTelemetry: Boolean = false) = DownloadSinkIntent(
        UUID.randomUUID(), 0, "batch-a-0", "DSCF0001.RAF", "image/x-fuji-raf",
        "Pictures/CamTransfer", expectedBytes = 3,
        telemetryContext = if (withTelemetry) CameraRuntimeTelemetryContext(
            CameraRuntimeCorrelationID.of("session-a"),
            generation = 7,
            executionState = CameraRuntimeExecutionState.DOWNLOADING,
        ) else null,
        telemetryCorrelations = if (withTelemetry) CameraRuntimeCorrelationIDs(
            submissionID = CameraRuntimeCorrelationID.of("submission-a"),
        ) else CameraRuntimeCorrelationIDs(),
    )

    private class FakeMediaStoreProvider(
        private val insertFailure: Throwable? = null,
        private val updateCount: Int = 1,
        private val readback: MediaStoreRow = MediaStoreRow(
            Uri.parse(PROVIDER_URI), "DSCF0001.RAF", "image/x-fuji-raf", false, 3,
        ),
        private val copyFailure: Throwable? = null,
        private val publishFailure: Throwable? = null,
        private val readFailure: Throwable? = null,
        private val findFailure: Throwable? = null,
        private val readbackSequence: ArrayDeque<MediaStoreRow>? = null,
        private val writeDelayMillis: Long = 0,
        private val firstProviderWrite: CompletableDeferred<Unit>? = null,
    ) : MediaStoreProvider {
        val output = ByteArrayOutputStream()
        var insertedUri: String? = null
        var pendingRow: MediaStoreRow? = null
        var openCount = 0
        var insertCount = 0
        var publishCount = 0
        var pending = false
        var deleted = false
        var deleteCount = 0
        var readCount = 0
        override fun insert(intent: DownloadSinkIntent): Uri {
            insertFailure?.let { throw it }
            insertCount++
            insertedUri = PROVIDER_URI
            pendingRow = MediaStoreRow(
                Uri.parse(PROVIDER_URI), MediaStorePending.name(intent), intent.mimeType, true, 0, ownedByApp = true,
            )
            pending = true
            return Uri.parse(PROVIDER_URI)
        }
        override fun find(uri: String): MediaStoreRow? {
            findFailure?.let { throw it }
            return if (pending) pendingRow else readback
        }
        override fun openInput(uri: String) = output.toByteArray().inputStream()
        override fun openOutput(uri: String): OutputStream = object : OutputStream() {
            init {
                openCount++
                output.reset()
            }
            override fun write(b: Int) {
                copyFailure?.let { throw it }
                firstProviderWrite?.complete(Unit)
                if (writeDelayMillis > 0) Thread.sleep(writeDelayMillis)
                output.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                copyFailure?.let { throw it }
                firstProviderWrite?.complete(Unit)
                if (writeDelayMillis > 0) Thread.sleep(writeDelayMillis)
                output.write(b, off, len)
            }
        }
        override fun publish(uri: String, displayName: String, pendingName: String): Int {
            val row = pendingRow ?: return 0
            if (!pending || !row.pending || !row.ownedByApp || row.uri.toString() != uri ||
                row.displayName != pendingName
            ) return 0
            publishCount++
            publishFailure?.let { throw it }
            pending = false
            return updateCount
        }
        override fun read(uri: String): MediaStoreRow {
            readFailure?.let { throw it }
            readCount += 1
            readbackSequence?.removeFirstOrNull()?.let { return it }
            return readback
        }
        override fun deleteIfPending(uri: String, intent: DownloadSinkIntent) {
            if (!pending || deleted || !MediaStorePending.matches(intent, uri, pendingRow)) return
            deleted = true
            pending = false
            deleteCount += 1
            output.reset()
        }
    }

    private companion object {
        val BYTES = byteArrayOf(1, 2, 3)
        const val PROVIDER_URI = "content://media/external_primary/images/media/1"
    }
}
