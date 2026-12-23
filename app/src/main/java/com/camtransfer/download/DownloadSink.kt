package com.camtransfer.download

import android.content.Context
import android.net.Uri
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.service.DownloadFolderSaveMode
import com.camtransfer.service.DownloadFolderSettingsStore
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.media.CameraMediaReference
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
    /** The selected SAF tree, when the folder setting uses a custom tree. */
    val customTreeUri: String? = null,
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

data class DownloadTargetResolution(
    val relativePath: String,
    val customTreeUri: String? = null,
)

/** Resolves the provider for a new batch and for a persisted recovery attempt. */
interface DownloadSinkFactory {
    fun forNew(): DownloadSink
    fun forRecovery(persistedSinkType: String?): DownloadSink
    fun targetForNew(media: CameraMediaReference): DownloadTargetResolution =
        DownloadTargetResolution(MediaStoreCollectionPolicy.target(
            media.identity.filename,
            MediaStoreCollectionPolicy.inferredMimeType(media.identity.filename),
        ).relativePath)
}

class StaticDownloadSinkFactory(private val sink: DownloadSink) : DownloadSinkFactory {
    override fun forNew(): DownloadSink = sink

    override fun forRecovery(persistedSinkType: String?): DownloadSink = sink
}

/**
 * Reads the user's folder setting at the operation boundary. Recovery keeps the
 * persisted provider type so changing the default folder cannot replay a
 * MediaStore commit through SAF or vice versa.
 */
class ConfiguredDownloadSinkFactory(
    private val context: Context,
    private val settingsStore: DownloadFolderSettingsStore = DownloadFolderSettingsStore(context),
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
) : DownloadSinkFactory {
    override fun forNew(): DownloadSink = sinkFor(settingsStore.load())

    override fun forRecovery(persistedSinkType: String?): DownloadSink {
        val settings = settingsStore.load()
        return when (persistedSinkType) {
            DownloadSinkType.SAF_DOCUMENT.name -> {
                val uri = settings.customTreeUri?.let(Uri::parse)
                    ?: throw SecurityException("recovery requires the previously selected SAF tree")
                SafDocumentDownloadSink(context, uri)
            }
            DownloadSinkType.MEDIA_STORE.name -> MediaStoreDownloadSink(context, telemetry)
            null -> sinkFor(settings)
            else -> throw IllegalStateException("unknown persisted download sink: $persistedSinkType")
        }
    }

    override fun targetForNew(media: CameraMediaReference): DownloadTargetResolution {
        val settings = settingsStore.load()
        val mimeType = MediaStoreCollectionPolicy.inferredMimeType(media.identity.filename)
        val mediaRoot = MediaStoreCollectionPolicy.target(media.identity.filename, mimeType)
            .relativePath.substringBeforeLast('/')
        val relativePath = if (settings.saveMode == DownloadFolderSaveMode.CUSTOM_TREE && !settings.customTreeUri.isNullOrBlank()) {
            com.camtransfer.service.DownloadFolderPathPolicy.relativePath(
                mediaRootDirectory = "",
                settings = settings,
                cameraDisplayName = media.identity.cameraID,
                captureDate = media.identity.captureDate,
            ).trim('/')
        } else {
            com.camtransfer.service.DownloadFolderPathPolicy.relativePath(
                mediaRootDirectory = mediaRoot,
                settings = settings,
                cameraDisplayName = media.identity.cameraID,
                captureDate = media.identity.captureDate,
            )
        }
        return DownloadTargetResolution(
            relativePath = relativePath,
            customTreeUri = settings.customTreeUri,
        )
    }

    private fun sinkFor(settings: com.camtransfer.service.DownloadFolderSettings): DownloadSink =
        if (settings.saveMode == DownloadFolderSaveMode.CUSTOM_TREE && !settings.customTreeUri.isNullOrBlank()) {
            SafDocumentDownloadSink(context, Uri.parse(settings.customTreeUri))
        } else {
            MediaStoreDownloadSink(context, telemetry)
        }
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

    suspend fun findInPath(
        allocationKey: String,
        stagingDescriptor: String? = null,
        relativePath: String? = null,
    ): ProviderDownloadObject? = find(allocationKey, stagingDescriptor)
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
        val objectRef = provider.findInPath(intent.externalAllocationKey, relativePath = intent.relativePath)
            ?: provider.allocate(intent)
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
        val objectRef = provider.findInPath(
            intent.externalAllocationKey,
            finalUri ?: stagingDescriptor,
            intent.relativePath,
        )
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
        val objectRef = provider.findInPath(intent.externalAllocationKey, stagingDescriptor, intent.relativePath) ?: return
        if (!objectRef.committed && objectRef.allocationKey == intent.externalAllocationKey &&
            objectRef.stagingDescriptor == stagingDescriptor && objectRef.finalDisplayName == intent.displayName
        ) provider.delete(objectRef)
    }
}
