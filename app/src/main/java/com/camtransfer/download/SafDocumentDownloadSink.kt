package com.camtransfer.download

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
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
        return findInPath(allocationKey, stagingDescriptor, null)
    }

    override suspend fun findInPath(
        allocationKey: String,
        stagingDescriptor: String?,
        relativePath: String?,
    ): ProviderDownloadObject? {
        requirePersistedAccess()
        if (stagingDescriptor != null) {
            val document = DocumentFile.fromSingleUri(context, Uri.parse(stagingDescriptor))
            if (document?.exists() == true) return objectFor(document, allocationKey)
        }
        val prefix = stagingNamePrefix(allocationKey)
        val document = locateDirectory(stagingDescriptor = null, relativePath = relativePath)
            .listFiles().firstOrNull { it.name?.startsWith(prefix) == true }
            ?: return null
        return objectFor(document, allocationKey)
    }

    override suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject {
        requirePersistedAccess()
        val stagingName = "${stagingNamePrefix(intent.externalAllocationKey)}${intent.displayName}.part"
        val document = requireNotNull(directoryFor(intent.relativePath).createFile(intent.mimeType, stagingName)) {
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
        requirePersistedAccess()
        val output = requireNotNull(resolver.openOutputStream(Uri.parse(objectRef.stagingDescriptor), "w")) {
            "SAF provider failed to open staging document"
        }
        return output.use { block(it) }
    }

    override suspend fun commit(
        objectRef: ProviderDownloadObject,
        expectedBytes: Long,
    ): DownloadCommitResult {
        requirePersistedAccess()
        val stagingUri = Uri.parse(objectRef.stagingDescriptor)
        val staging = requireNotNull(DocumentFile.fromSingleUri(context, stagingUri))
        check(expectedBytes > 0 && staging.length() == expectedBytes) { "SAF staging size mismatch" }
        // SingleDocumentFile.renameTo is unsupported. The provider may return a different URI.
        val uri = requireNotNull(DocumentsContract.renameDocument(resolver, stagingUri, objectRef.finalDisplayName))
        val document = requireNotNull(DocumentFile.fromSingleUri(context, uri))
        check(document.name == objectRef.finalDisplayName) { "SAF committed name mismatch" }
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
            observedSize = document.length(),
            finalDisplayName = name.removePrefix(stagingNamePrefix(allocationKey)).removeSuffix(".part"),
        )
    }

    private fun requireTree(): DocumentFile = requireNotNull(DocumentFile.fromTreeUri(context, treeUri)) {
        "invalid SAF tree URI"
    }

    private fun directoryFor(relativePath: String): DocumentFile {
        val root = requireTree()
        val segments = relativePath.split('/').map(String::trim).filter(String::isNotEmpty)
        return segments.fold(root) { parent, segment ->
            parent.findFile(segment)?.takeIf { it.isDirectory }
                ?: requireNotNull(parent.createDirectory(segment)) {
                    "SAF provider failed to create directory: $segment"
                }
        }
    }

    /** Recovery lookup is intentionally conservative. The journal's target path is
     * validated by the runtime and the provider URI remains the authoritative handle. */
    private fun locateDirectory(stagingDescriptor: String?, relativePath: String?): DocumentFile =
        if (!relativePath.isNullOrBlank()) directoryFor(relativePath) else requireTree()

    private fun requirePersistedAccess() {
        if (resolver.persistedUriPermissions.none { it.uri == treeUri && it.isReadPermission && it.isWritePermission }) {
            throw SecurityException("SAF tree requires persisted read and write permissions")
        }
    }

    private fun stagingNamePrefix(allocationKey: String): String = ".camtransfer-$allocationKey-"
}
