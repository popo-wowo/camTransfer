package com.camtransfer.download

import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import java.io.OutputStream
import java.util.UUID

enum class DownloadSinkType {
    MEDIA_STORE,
    SAF_DOCUMENT,
}

data class DownloadSinkIntent(
    val itemID: UUID,
    val ordinal: Int,
    val externalAllocationKey: String,
    val displayName: String,
    val mimeType: String,
    val relativePath: String,
    val expectedBytes: Long = 0L,
    val telemetryContext: CameraRuntimeTelemetryContext? = null,
    val telemetryCorrelations: CameraRuntimeCorrelationIDs = CameraRuntimeCorrelationIDs(),
    val verifiedHash: String? = null,
)

data class DownloadCommitResult(
    val finalUri: String,
    val verifiedSize: Long,
    val verifiedHash: String?,
)

sealed interface DownloadReconciliation {
    data object Allocate : DownloadReconciliation
    data class Adopt(
        val stagingDescriptor: String,
        val finalUri: String?,
    ) : DownloadReconciliation

    data class ResumeLocal(
        val stagingDescriptor: String,
        val providerUri: String?,
    ) : DownloadReconciliation

    data class AlreadyCommitted(
        val finalUri: String,
    ) : DownloadReconciliation
}

interface DownloadAllocation : CameraDownloadSink {
    val stagingDescriptor: String
    suspend fun verifyStaging(expectedBytes: Long): String? = null
    suspend fun prepareProvider(): String? = null
    suspend fun copyToProvider() = Unit
    suspend fun publishAndReadback(expectedBytes: Long): DownloadCommitResult = commit(expectedBytes)
    suspend fun cleanupVerified() = Unit
    suspend fun commit(expectedBytes: Long): DownloadCommitResult
    suspend fun abort()
}

class DownloadCommitException(
    val commitStage: DownloadCommitJournalPhase,
    val providerUri: String?,
    val providerUpdateCount: Int?,
    val expectedBytes: Long?,
    val actualBytes: Long?,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

interface DownloadSink {
    val sinkType: DownloadSinkType
    suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation
    suspend fun resumeLocal(intent: DownloadSinkIntent, stagingDescriptor: String, providerUri: String?): DownloadAllocation? = null
    suspend fun cleanupVerified(intent: DownloadSinkIntent, stagingDescriptor: String?) = Unit
    suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation

    suspend fun discard(
        intent: DownloadSinkIntent,
        stagingDescriptor: String?,
        providerUri: String?,
    ) = Unit
}

data class ProviderDownloadObject(
    val allocationKey: String,
    val stagingDescriptor: String,
    val finalUri: String?,
    val committed: Boolean,
    val finalDisplayName: String,
    val observedSize: Long? = null,
)

interface DownloadDocumentProvider {
    suspend fun find(
        allocationKey: String,
        stagingDescriptor: String? = null,
    ): ProviderDownloadObject?
    suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject
    suspend fun <T> write(
        objectRef: ProviderDownloadObject,
        block: suspend (OutputStream) -> T,
    ): T

    suspend fun commit(
        objectRef: ProviderDownloadObject,
        expectedBytes: Long,
    ): DownloadCommitResult

    suspend fun delete(objectRef: ProviderDownloadObject)
}

open class ProviderBackedDownloadSink(
    final override val sinkType: DownloadSinkType,
    private val provider: DownloadDocumentProvider,
) : DownloadSink {
    override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
        val objectRef = provider.find(intent.externalAllocationKey) ?: provider.allocate(intent)
        check(!objectRef.committed) { "Refusing to overwrite a committed document" }
        return object : DownloadAllocation {
            override val stagingDescriptor: String = objectRef.stagingDescriptor

            override suspend fun <T> withOutputStream(
                block: suspend (OutputStream) -> T,
            ): T = provider.write(objectRef, block)

            override suspend fun commit(expectedBytes: Long): DownloadCommitResult =
                provider.commit(objectRef, expectedBytes)

            override suspend fun abort() {
                val current = provider.find(intent.externalAllocationKey, stagingDescriptor) ?: return
                if (!current.committed) provider.delete(current)
            }
        }
    }

    override suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation {
        val objectRef = provider.find(intent.externalAllocationKey, finalUri ?: stagingDescriptor)
        if (objectRef == null) {
            check(persistedPhase < DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED) {
                "Document publication outcome unknown, refusing duplicate allocation"
            }
            return DownloadReconciliation.Allocate
        }
        if (objectRef.committed) {
            check(persistedPhase >= DownloadCommitJournalPhase.COMMIT_STARTED &&
                intent.expectedBytes > 0 && objectRef.observedSize == intent.expectedBytes &&
                objectRef.finalDisplayName == intent.displayName
            ) { "Committed document does not match verified download" }
            return DownloadReconciliation.AlreadyCommitted(
                requireNotNull(objectRef.finalUri ?: finalUri) {
                    "committed provider object must expose a final URI"
                },
            )
        }
        return DownloadReconciliation.Adopt(
            stagingDescriptor = objectRef.stagingDescriptor,
            finalUri = objectRef.finalUri,
        )
    }

    override suspend fun discard(
        intent: DownloadSinkIntent,
        stagingDescriptor: String?,
        providerUri: String?,
    ) {
        if (stagingDescriptor == null) return
        val objectRef = provider.find(intent.externalAllocationKey, stagingDescriptor) ?: return
        if (!objectRef.committed && objectRef.allocationKey == intent.externalAllocationKey &&
            objectRef.stagingDescriptor == stagingDescriptor && objectRef.finalDisplayName == intent.displayName
        ) provider.delete(objectRef)
    }
}
