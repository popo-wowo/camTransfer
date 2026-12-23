package com.camtransfer.download

import com.camtransfer.persistence.DownloadCommitJournalPhase
import java.io.OutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSinkReconciliationTest {

    @Test
    fun mediaStoreProviderCopyChecksCancellationAtEveryChunkBoundary() {
        val source = File("src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt").readText()
        val copy = source.substringAfter("override suspend fun copyToProvider()")
            .substringBefore("override suspend fun publishAndReadback")

        assertTrue(copy.contains("currentCoroutineContext().ensureActive()"))
        assertTrue(copy.indexOf("ensureActive()") < copy.indexOf("output.write"))
    }

    @Test
    fun providerAllocationIsAdoptedByDeterministicKeyInsteadOfDuplicated() = runBlocking {
        val provider = FakeProvider()
        val sink = ProviderBackedDownloadSink(DownloadSinkType.MEDIA_STORE, provider)
        val intent = intent()
        provider.objects[intent.externalAllocationKey] = ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = "content://pending/existing",
            finalUri = null,
            committed = false,
            finalDisplayName = intent.displayName,
        )

        val reconciliation = sink.reconcile(
            intent = intent,
            persistedPhase = DownloadCommitJournalPhase.INTENT_PERSISTED,
            stagingDescriptor = null,
            finalUri = null,
        )

        assertEquals(
            DownloadReconciliation.Adopt("content://pending/existing", finalUri = null),
            reconciliation,
        )
        assertEquals(0, provider.allocateCalls)
    }

    @Test
    fun committedProviderObjectIsRecognizedAcrossCrashWindow() = runBlocking {
        val provider = FakeProvider()
        val sink = ProviderBackedDownloadSink(DownloadSinkType.SAF_DOCUMENT, provider)
        val intent = intent()
        provider.objects[intent.externalAllocationKey] = ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = "content://staging/existing",
            finalUri = "content://final/existing",
            committed = true,
            finalDisplayName = intent.displayName,
            observedSize = 3,
        )

        val reconciliation = sink.reconcile(
            intent,
            DownloadCommitJournalPhase.COMMIT_STARTED,
            stagingDescriptor = "content://staging/existing",
            finalUri = null,
        )

        assertTrue(reconciliation is DownloadReconciliation.AlreadyCommitted)
        assertEquals("content://final/existing", (reconciliation as DownloadReconciliation.AlreadyCommitted).finalUri)
    }

    @Test
    fun committedProviderObjectWithWrongSizeIsPreservedAndBlocksReplay() = runBlocking {
        val provider = FakeProvider()
        val sink = ProviderBackedDownloadSink(DownloadSinkType.MEDIA_STORE, provider)
        val intent = intent().copy(expectedBytes = 10)
        provider.objects[intent.externalAllocationKey] = ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = "content://staging/truncated",
            finalUri = "content://final/truncated",
            committed = true,
            finalDisplayName = intent.displayName,
            observedSize = 3,
        )

        val result = runCatching {
            sink.reconcile(
                intent,
                DownloadCommitJournalPhase.COMMIT_STARTED,
                stagingDescriptor = "content://staging/truncated",
                finalUri = null,
            )
        }
        assertTrue(result.isFailure)
        assertEquals(0, provider.deleteCalls)
        assertEquals(0, provider.allocateCalls)
    }

    private fun intent() = DownloadSinkIntent(
        itemID = UUID.randomUUID(),
        ordinal = 0,
        externalAllocationKey = "batch-a-0",
        displayName = "DSCF0001.JPG",
        mimeType = "image/jpeg",
        relativePath = "Pictures/CamTransfer",
        expectedBytes = 3,
    )

    private class FakeProvider : DownloadDocumentProvider {
        val objects = mutableMapOf<String, ProviderDownloadObject>()
        var allocateCalls = 0
        var deleteCalls = 0

        override suspend fun find(
            allocationKey: String,
            stagingDescriptor: String?,
        ): ProviderDownloadObject? = objects[allocationKey]

        override suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject {
            allocateCalls += 1
            return ProviderDownloadObject(
                intent.externalAllocationKey,
                "content://pending/new",
                null,
                false,
                intent.displayName,
            )
                .also { objects[intent.externalAllocationKey] = it }
        }

        override suspend fun <T> write(
            objectRef: ProviderDownloadObject,
            block: suspend (OutputStream) -> T,
        ): T = block(OutputStream.nullOutputStream())

        override suspend fun commit(objectRef: ProviderDownloadObject, expectedBytes: Long): DownloadCommitResult =
            DownloadCommitResult("content://final/new", expectedBytes, null)

        override suspend fun delete(objectRef: ProviderDownloadObject) {
            deleteCalls += 1
        }
    }
}
