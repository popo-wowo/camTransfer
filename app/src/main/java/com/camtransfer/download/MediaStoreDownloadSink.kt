package com.camtransfer.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.OutputStream

class MediaStoreDownloadSink(
    context: Context,
) : DownloadSink by ProviderBackedDownloadSink(
    sinkType = DownloadSinkType.MEDIA_STORE,
    provider = MediaStoreDocumentProvider(context.applicationContext),
)

private class MediaStoreDocumentProvider(
    private val context: Context,
) : DownloadDocumentProvider {
    private val resolver get() = context.contentResolver

    override suspend fun find(
        allocationKey: String,
        stagingDescriptor: String?,
    ): ProviderDownloadObject? {
        if (stagingDescriptor != null) {
            val uri = Uri.parse(stagingDescriptor)
            readObject(uri, allocationKey)?.let { return it }
        }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val prefix = stagingNamePrefix(allocationKey)
        resolver.query(
            collection,
            PROJECTION,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("$prefix%"),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            return cursorObject(ContentUris.withAppendedId(collection, id), allocationKey, cursor)
        }
        return null
    }

    override suspend fun allocate(intent: DownloadSinkIntent): ProviderDownloadObject {
        val stagingName = "${stagingNamePrefix(intent.externalAllocationKey)}${intent.displayName}.part"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, stagingName)
            put(MediaStore.MediaColumns.MIME_TYPE, intent.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, intent.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(
            resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values),
        ) { "MediaStore failed to allocate pending download" }
        return ProviderDownloadObject(
            allocationKey = intent.externalAllocationKey,
            stagingDescriptor = uri.toString(),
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
            "MediaStore failed to open pending download"
        }
        return output.use { block(it) }
    }

    override suspend fun commit(
        objectRef: ProviderDownloadObject,
        expectedBytes: Long,
    ): DownloadCommitResult {
        val uri = Uri.parse(objectRef.stagingDescriptor)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, objectRef.finalDisplayName)
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        check(resolver.update(uri, values, null, null) == 1) {
            "MediaStore failed to commit pending download"
        }
        val verifiedSize = resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        } ?: expectedBytes
        check(verifiedSize == expectedBytes) {
            "MediaStore committed size mismatch: expected=$expectedBytes actual=$verifiedSize"
        }
        return DownloadCommitResult(uri.toString(), verifiedSize, null)
    }

    override suspend fun delete(objectRef: ProviderDownloadObject) {
        resolver.delete(Uri.parse(objectRef.stagingDescriptor), null, null)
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
        return ProviderDownloadObject(
            allocationKey = allocationKey,
            stagingDescriptor = uri.toString(),
            finalUri = if (pending) null else uri.toString(),
            committed = !pending,
            finalDisplayName = finalName(displayName, allocationKey),
        )
    }

    private fun finalName(displayName: String, allocationKey: String): String = displayName
        .removePrefix(stagingNamePrefix(allocationKey))
        .removeSuffix(".part")

    private fun stagingNamePrefix(allocationKey: String): String = ".camtransfer-$allocationKey-"

    private companion object {
        val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.IS_PENDING,
        )
    }
}
