package com.camtransfer.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.camtransfer.persistence.DownloadCommitJournalPhase
import java.io.OutputStream

class MediaStoreDownloadSink(
    context: Context,
) : DownloadSink {
    override val sinkType = DownloadSinkType.MEDIA_STORE
    private val provider = MediaStoreDocumentProvider(context.applicationContext)

    override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
        val objectRef = provider.find(intent, intent.externalAllocationKey, null) ?: provider.allocate(intent)
        return object : DownloadAllocation {
            override val stagingDescriptor = objectRef.stagingDescriptor

            override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T =
                provider.write(objectRef, block)

            override suspend fun commit(expectedBytes: Long): DownloadCommitResult =
                provider.commit(objectRef, expectedBytes)

            override suspend fun abort() = provider.delete(objectRef)
        }
    }

    override suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation {
        val objectRef = provider.find(intent, intent.externalAllocationKey, stagingDescriptor)
            ?: return DownloadReconciliation.Allocate
        if (objectRef.committed && (intent.expectedBytes <= 0L || objectRef.observedSize == intent.expectedBytes)) {
            return DownloadReconciliation.AlreadyCommitted(
                requireNotNull(objectRef.finalUri ?: finalUri) {
                    "committed MediaStore object must expose a final URI"
                },
            )
        }
        if (objectRef.committed) provider.delete(objectRef)
        return DownloadReconciliation.Allocate
    }

    override suspend fun discard(
        externalAllocationKey: String,
        stagingDescriptor: String?,
        finalUri: String?,
    ) {
        val objectRef = provider.findForDiscard(externalAllocationKey, stagingDescriptor ?: finalUri) ?: return
        if (!objectRef.committed) provider.delete(objectRef)
    }
}

private class MediaStoreDocumentProvider(
    private val context: Context,
) {
    private val resolver get() = context.contentResolver

    suspend fun find(
        intent: DownloadSinkIntent,
        allocationKey: String,
        stagingDescriptor: String?,
    ): ProviderDownloadObject? {
        if (stagingDescriptor != null) {
            val uri = Uri.parse(stagingDescriptor)
            readObject(uri, allocationKey)?.let { return it }
        }
        val target = MediaStoreCollectionPolicy.target(intent.displayName, intent.mimeType)
        return findInCollection(collectionUri(target.collection), allocationKey)
    }

    suspend fun findForDiscard(
        allocationKey: String,
        descriptor: String?,
    ): ProviderDownloadObject? {
        if (descriptor != null) {
            val uri = Uri.parse(descriptor)
            readObject(uri, allocationKey)?.let { return it }
        }
        return MediaStoreCollectionKind.entries.firstNotNullOfOrNull { kind ->
            findInCollection(collectionUri(kind), allocationKey)
        }
    }

    suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject {
        val target = MediaStoreCollectionPolicy.target(intent.displayName, intent.mimeType)
        val stagingName = "${stagingNamePrefix(intent.externalAllocationKey)}${intent.displayName}.part"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, stagingName)
            put(MediaStore.MediaColumns.MIME_TYPE, intent.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(collectionUri(target.collection), values)) {
            "MediaStore failed to allocate pending download"
        }
        return ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = uri.toString(),
            finalUri = null,
            committed = false,
            finalDisplayName = intent.displayName,
        )
    }

    suspend fun <T> write(
        objectRef: ProviderDownloadObject,
        block: suspend (OutputStream) -> T,
    ): T {
        val output = requireNotNull(resolver.openOutputStream(Uri.parse(objectRef.stagingDescriptor), "w")) {
            "MediaStore failed to open pending download"
        }
        return output.use { block(it) }
    }

    suspend fun commit(objectRef: ProviderDownloadObject, expectedBytes: Long): DownloadCommitResult {
        val uri = Uri.parse(objectRef.stagingDescriptor)
        val verifiedSize = resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null } ?: 0L
        check(verifiedSize == expectedBytes) {
            "MediaStore pending size mismatch: expected=$expectedBytes actual=$verifiedSize"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, objectRef.finalDisplayName)
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        check(resolver.update(uri, values, null, null) == 1) {
            "MediaStore failed to commit pending download"
        }
        return DownloadCommitResult(uri.toString(), verifiedSize, null)
    }

    suspend fun delete(objectRef: ProviderDownloadObject) {
        resolver.delete(Uri.parse(objectRef.stagingDescriptor), null, null)
    }

    private fun findInCollection(
        collection: Uri,
        allocationKey: String,
    ): ProviderDownloadObject? {
        val prefix = stagingNamePrefix(allocationKey)
        return resolver.query(
            collection,
            PROJECTION,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("$prefix%"),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            cursorObject(ContentUris.withAppendedId(collection, id), allocationKey, cursor)
        }
    }

    private fun readObject(uri: Uri, allocationKey: String): ProviderDownloadObject? =
        resolver.query(uri, PROJECTION, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null else cursorObject(uri, allocationKey, cursor)
        }

    private fun cursorObject(
        uri: Uri,
        allocationKey: String,
        cursor: android.database.Cursor,
    ): ProviderDownloadObject {
        val displayName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
        val pending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) != 0
        val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
        return ProviderDownloadObject(
            allocationKey = allocationKey,
            stagingDescriptor = uri.toString(),
            finalUri = if (pending) null else uri.toString(),
            committed = !pending,
            finalDisplayName = displayName.removePrefix(stagingNamePrefix(allocationKey)).removeSuffix(".part"),
            observedSize = sizeIndex.takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong),
        )
    }

    private fun collectionUri(kind: MediaStoreCollectionKind): Uri = when (kind) {
        MediaStoreCollectionKind.IMAGES ->
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaStoreCollectionKind.VIDEO ->
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaStoreCollectionKind.DOWNLOADS ->
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    private fun stagingNamePrefix(allocationKey: String) = ".camtransfer-$allocationKey-"

    private companion object {
        val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.SIZE,
        )
    }
}
