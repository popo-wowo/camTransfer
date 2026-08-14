package com.camtransfer.download

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.persistence.DownloadCommitJournalPhase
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
    fun cancelledCopyKeepsAppStagingAndProviderUri() = runBlocking {
        val provider = FakeMediaStoreProvider(copyFailure = CancellationException("cancelled"))
        val allocation = sink(provider).acquire(intent())
        allocation.withOutputStream { it.write(BYTES) }

        assertEquals(PROVIDER_URI, allocation.prepareProvider())
        assertTrue(runCatching { allocation.copyToProvider() }.exceptionOrNull() is CancellationException)
        assertTrue(File(allocation.stagingDescriptor).exists())
        assertEquals(PROVIDER_URI, provider.insertedUri)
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
    ) : MediaStoreProvider {
        val output = ByteArrayOutputStream()
        var insertedUri: String? = null
        override fun insert(intent: DownloadSinkIntent): Uri {
            insertFailure?.let { throw it }
            insertedUri = PROVIDER_URI
            return Uri.parse(PROVIDER_URI)
        }
        override fun find(intent: DownloadSinkIntent, descriptor: String?): MediaStoreRow? {
            findFailure?.let { throw it }
            return descriptor?.let { readback.copy(uri = Uri.parse(it), pending = true) }
        }
        override fun findUri(key: String): String? = insertedUri
        override fun openOutput(uri: String): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                copyFailure?.let { throw it }
                output.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                copyFailure?.let { throw it }
                output.write(b, off, len)
            }
        }
        override fun publish(uri: String, displayName: String): Int {
            publishFailure?.let { throw it }
            return updateCount
        }
        override fun read(uri: String): MediaStoreRow {
            readFailure?.let { throw it }
            return readback
        }
        override fun deleteIfPending(uri: String?) = Unit
    }

    private companion object {
        val BYTES = byteArrayOf(1, 2, 3)
        const val PROVIDER_URI = "content://media/external/images/media/1"
    }
}
