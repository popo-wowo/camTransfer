package com.camtransfer.download

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.OutputStream

class SafDocumentDownloadSink(
    context: Context,
    treeUri: Uri,
) : DownloadSink by ProviderBackedDownloadSink(
    sinkType = DownloadSinkType.SAF_DOCUMENT,
    provider = SafDownloadDocumentProvider(context.applicationContext, treeUri),
)

private class SafDownloadDocumentProvider(
    private val context: Context,
    private val treeUri: Uri,
) : DownloadDocumentProvider {
    private val resolver get() = context.contentResolver

    override suspend fun find(
        allocationKey: String,
        stagingDescriptor: String?,
    ): ProviderDownloadObject? {
        if (stagingDescriptor != null) {
            val document = DocumentFile.fromSingleUri(context, Uri.parse(stagingDescriptor))
            if (document?.exists() == true) return objectFor(document, allocationKey)
        }
        val prefix = stagingNamePrefix(allocationKey)
        val document = requireTree().listFiles().firstOrNull { it.name?.startsWith(prefix) == true }
            ?: return null
        return objectFor(document, allocationKey)
    }

    override suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject {
        requirePersistedWritePermission()
        val stagingName = "${stagingNamePrefix(intent.externalAllocationKey)}${intent.displayName}.part"
        val document = requireNotNull(requireTree().createFile(intent.mimeType, stagingName)) {
            "SAF provider failed to allocate staging document"
        }
        return ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = document.uri.toString(),
            finalUri = null,
            committed = false,
            finalDisplayName = intent.displayName,
        )
    }

    override suspend fun <T> write(
        objectRef: ProviderDownloadObject,
        block: suspend (OutputStream) -> T,
    ): T {
        val output = requireNotNull(resolver.openOutputStream(Uri.parse(objectRef.stagingDescriptor), "w")) {
            "SAF provider failed to open staging document"
        }
        return output.use { block(it) }
    }

    override suspend fun commit(
        objectRef: ProviderDownloadObject,
        expectedBytes: Long,
    ): DownloadCommitResult {
        val document = requireNotNull(DocumentFile.fromSingleUri(context, Uri.parse(objectRef.stagingDescriptor)))
        check(document.renameTo(objectRef.finalDisplayName)) { "SAF provider failed to commit staging document" }
        val verifiedSize = document.length()
        check(verifiedSize == expectedBytes) {
            "SAF committed size mismatch: expected=$expectedBytes actual=$verifiedSize"
        }
        return DownloadCommitResult(document.uri.toString(), verifiedSize, null)
    }

    override suspend fun delete(objectRef: ProviderDownloadObject) {
        DocumentFile.fromSingleUri(context, Uri.parse(objectRef.stagingDescriptor))?.delete()
    }

    private fun objectFor(document: DocumentFile, allocationKey: String): ProviderDownloadObject {
        val name = document.name.orEmpty()
        val isStaging = name.startsWith(stagingNamePrefix(allocationKey)) && name.endsWith(".part")
        return ProviderDownloadObject(
            allocationKey = allocationKey,
            stagingDescriptor = document.uri.toString(),
            finalUri = if (isStaging) null else document.uri.toString(),
            committed = !isStaging,
            finalDisplayName = name.removePrefix(stagingNamePrefix(allocationKey)).removeSuffix(".part"),
        )
    }

    private fun requireTree(): DocumentFile = requireNotNull(DocumentFile.fromTreeUri(context, treeUri)) {
        "invalid SAF tree URI"
    }

    private fun requirePersistedWritePermission() {
        check(context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }) { "SAF tree URI does not have persisted write permission" }
    }

    private fun stagingNamePrefix(allocationKey: String): String = ".camtransfer-$allocationKey-"
}
