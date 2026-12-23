package com.camtransfer.download

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.camtransfer.persistence.DownloadCommitJournalPhase
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.InputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext

class MediaStoreDownloadSink internal constructor(
    private val stagingStore: AppDownloadStagingStore,
    private val provider: MediaStoreProvider,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
) : DownloadSink {
    override val sinkType = DownloadSinkType.MEDIA_STORE

    constructor(
        context: Context,
        telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    ) : this(
        AppDownloadStagingStore(context.applicationContext),
        MediaStoreDocumentProvider(context.applicationContext),
        telemetry,
    )

    override suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation {
        val staging = stagingStore.fileFor(intent.externalAllocationKey, intent.displayName)
        return Allocation(intent, staging, provider, null, telemetry)
    }

    override suspend fun resumeLocal(
        intent: DownloadSinkIntent,
        stagingDescriptor: String,
        providerUri: String?,
    ): DownloadAllocation = Allocation(intent, File(stagingDescriptor), provider, providerUri, telemetry)

    override suspend fun cleanupVerified(stagingDescriptor: String?) {
        if (stagingDescriptor != null) File(stagingDescriptor).delete()
    }

    override suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation {
        val staging = stagingDescriptor?.let(::File)
        val row = try {
            provider.find(intent, finalUri)
        } catch (error: Throwable) {
            val context = intent.telemetryContext
            if (context != null) {
                telemetry.emitSafely(
                    CameraRuntimeLogEvent.create(
                        event = CameraRuntimeEvent.MEDIA_STORE_FAILED,
                        context = context,
                        owner = CameraRuntimeOwner.MEDIA_STORE,
                        evidence = CameraRuntimeLogEvidence(
                            outcome = CameraRuntimeOutcome.FAILED,
                            bytes = intent.expectedBytes,
                            errorType = CameraRuntimeDiagnosticCode.of("RECONCILE_QUERY"),
                        ),
                        correlations = intent.telemetryCorrelations,
                    ),
                )
            }
            throw error
        }
        if (row != null && !row.pending) {
            if (persistedPhase < DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED ||
                finalUri != row.uri.toString() || intent.expectedBytes <= 0 || row.size != intent.expectedBytes ||
                !compatibleDisplayName(intent.displayName, row.displayName) ||
                !compatibleMime(intent.mimeType, row.mimeType) ||
                (intent.verifiedHash != null && digest { provider.openInput(finalUri) } != intent.verifiedHash)
            ) throw IOException("Published media cannot be verified, refusing to overwrite or duplicate it")
            emit(
                intent,
                CameraRuntimeEvent.MEDIA_STORE_READBACK_VERIFIED,
                CameraRuntimeOutcome.SUCCESS,
                telemetry,
                row.size,
            )
            return DownloadReconciliation.AlreadyCommitted(row.uri.toString())
        }
        if (persistedPhase >= DownloadCommitJournalPhase.COMMIT_PUBLISHED ||
            (persistedPhase == DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED &&
                (finalUri == null || row?.uri?.toString() != finalUri))
        ) throw IOException("MediaStore publication outcome unknown")
        if (persistedPhase >= DownloadCommitJournalPhase.TRANSFER_VERIFIED &&
            staging != null && staging.isFile && intent.expectedBytes > 0 && staging.length() == intent.expectedBytes &&
            intent.verifiedHash != null && digest { staging.inputStream() } == intent.verifiedHash
        ) {
            return DownloadReconciliation.ResumeLocal(staging.path, row?.uri?.toString())
        }
        return DownloadReconciliation.Allocate
    }

    override suspend fun discard(externalAllocationKey: String, stagingDescriptor: String?, finalUri: String?) {
        if (stagingDescriptor != null) File(stagingDescriptor).delete()
        provider.deleteIfPending(finalUri ?: provider.findUri(externalAllocationKey))
    }

    private class Allocation(
        private val intent: DownloadSinkIntent,
        private val staging: File,
        private val provider: MediaStoreProvider,
        private var providerUri: String?,
        private val telemetry: CameraRuntimeTelemetrySink,
    ) : DownloadAllocation {
        private var commitStartedEmitted = false
        private var readbackVerified = false
        private var hash = intent.verifiedHash
        private var copyVerified = false
        override val stagingDescriptor: String get() = staging.path

        override suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T {
            staging.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            val result = DigestOutputStream(FileOutputStream(staging, false), digest).use { block(it) }
            hash = digest.hex()
            return result
        }

        override suspend fun verifyStaging(expectedBytes: Long): String {
            if (expectedBytes <= 0 || staging.length() != expectedBytes || hash == null) {
                throw IOException("Download staging length mismatch")
            }
            return requireNotNull(hash)
        }

        override suspend fun prepareProvider(): String {
            emitCommitStarted()
            if (providerUri != null) return providerUri!!
            providerUri = try {
                val existing = provider.find(intent, null)
                check(existing == null || existing.pending) { "Cannot overwrite published media" }
                existing?.uri?.toString() ?: provider.insert(intent).toString()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                emitFailure("INSERT")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.COMMIT_STARTED, null, null,
                    intent.expectedBytes, staging.length(), "MediaStore insert failed", error,
                )
            }
            return providerUri!!
        }

        override suspend fun copyToProvider() {
            val uri = requireNotNull(providerUri) { "provider URI must be persisted before copy" }
            try {
                FileInputStream(staging).use { input ->
                    provider.openOutput(uri).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                        output.flush()
                    }
                }
                // Verify bytes while the row is still private and the copy can be cancelled.
                if (digest { provider.openInput(uri) } != hash) throw IOException("MediaStore content mismatch")
                copyVerified = true
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                emitFailure("COPY")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.COMMIT_STARTED, uri, null,
                    intent.expectedBytes, staging.length(), "MediaStore copy failed", error,
                )
            }
        }

        override suspend fun publishAndReadback(expectedBytes: Long): DownloadCommitResult {
            emitCommitStarted()
            val uri = requireNotNull(providerUri)
            check(copyVerified) { "MediaStore copy must be verified before publication" }
            verifyStaging(expectedBytes)
            val updateCount = try {
                provider.publish(uri, intent.displayName)
            } catch (error: Throwable) {
                emitFailure("PUBLISH")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.COMMIT_PUBLISHED, uri, null,
                    expectedBytes, null, "MediaStore publish failed", error,
                )
            }
            if (updateCount != 1) {
                emitFailure("PUBLISH_COUNT")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.COMMIT_PUBLISHED, uri, updateCount,
                    expectedBytes, provider.read(uri)?.size, "MediaStore publish update count was $updateCount",
                    IOException("MediaStore publish outcome requires reconciliation"),
                )
            }
            emit(CameraRuntimeEvent.MEDIA_STORE_PUBLISHED, CameraRuntimeOutcome.SUCCESS, expectedBytes)
            val row = try {
                readbackWithRetry(uri, expectedBytes).also { row ->
                    if (isCompatibleReadback(row, expectedBytes) && digest { provider.openInput(uri) } != hash) {
                        throw IOException("Published MediaStore bytes differ from staging")
                    }
                }
            } catch (error: Throwable) {
                emitFailure("READBACK_QUERY")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.READBACK_VERIFIED, uri, updateCount,
                    expectedBytes, null, "MediaStore readback query failed", error,
                )
            }
            if (!isCompatibleReadback(row, expectedBytes)) {
                emitFailure("READBACK_MISMATCH")
                throw DownloadCommitException(
                    DownloadCommitJournalPhase.READBACK_VERIFIED, uri, updateCount,
                    expectedBytes, row?.size, "MediaStore readback verification failed",
                )
            }
            val verifiedRow = requireNotNull(row)
            emit(CameraRuntimeEvent.MEDIA_STORE_READBACK_VERIFIED, CameraRuntimeOutcome.SUCCESS, verifiedRow.size)
            readbackVerified = true
            return DownloadCommitResult(uri, verifiedRow.size, hash)
        }

        private suspend fun readbackWithRetry(uri: String, expectedBytes: Long): MediaStoreRow? {
            var row: MediaStoreRow? = null
            repeat(READBACK_ATTEMPTS) { attempt ->
                row = provider.read(uri)
                if (isCompatibleReadback(row, expectedBytes)) return row
                if (attempt + 1 < READBACK_ATTEMPTS) delay(READBACK_RETRY_DELAY_MS)
            }
            return row
        }

        private fun isCompatibleReadback(row: MediaStoreRow?, expectedBytes: Long): Boolean =
            row != null && row.uri.toString() == providerUri && !row.pending && row.size == expectedBytes &&
                compatibleDisplayName(intent.displayName, row.displayName) &&
                compatibleMime(intent.mimeType, row.mimeType)

        override suspend fun cleanupVerified() {
            staging.delete()
        }

        override suspend fun commit(expectedBytes: Long): DownloadCommitResult {
            prepareProvider()
            copyToProvider()
            return publishAndReadback(expectedBytes)
        }

        override suspend fun abort() {
            if (readbackVerified) return
            staging.delete()
            provider.deleteIfPending(providerUri)
        }

        private fun emitFailure(code: String) {
            val context = intent.telemetryContext ?: return
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = CameraRuntimeEvent.MEDIA_STORE_FAILED,
                    context = context,
                    owner = CameraRuntimeOwner.MEDIA_STORE,
                    evidence = CameraRuntimeLogEvidence(
                        outcome = CameraRuntimeOutcome.FAILED,
                        bytes = intent.expectedBytes,
                        errorType = CameraRuntimeDiagnosticCode.of(code),
                    ),
                    correlations = intent.telemetryCorrelations,
                ),
            )
        }

        private fun emitCommitStarted() {
            if (commitStartedEmitted) return
            commitStartedEmitted = true
            emit(CameraRuntimeEvent.MEDIA_STORE_STARTED, CameraRuntimeOutcome.ACCEPTED, intent.expectedBytes)
        }

        private fun emit(event: CameraRuntimeEvent, outcome: CameraRuntimeOutcome, bytes: Long) {
            val context = intent.telemetryContext ?: return
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = event,
                    context = context,
                    owner = CameraRuntimeOwner.MEDIA_STORE,
                    evidence = CameraRuntimeLogEvidence(outcome = outcome, bytes = bytes),
                    correlations = intent.telemetryCorrelations,
                ),
            )
        }
    }

    private class MediaStoreDocumentProvider(private val context: Context) : MediaStoreProvider {
        private val resolver: ContentResolver get() = context.contentResolver

        override fun insert(intent: DownloadSinkIntent): Uri {
            val target = MediaStoreCollectionPolicy.target(intent.displayName, intent.mimeType)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, stagingName(intent.externalAllocationKey, intent.displayName))
                put(MediaStore.MediaColumns.MIME_TYPE, intent.mimeType.trim().lowercase())
                put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            return requireNotNull(resolver.insert(collectionUri(target.collection), values))
        }

        override fun find(intent: DownloadSinkIntent, descriptor: String?): MediaStoreRow? {
            if (descriptor != null) read(Uri.parse(descriptor))?.let { return it }
            val target = MediaStoreCollectionPolicy.target(intent.displayName, intent.mimeType)
            return queryCollection(collectionUri(target.collection), intent.externalAllocationKey)
        }

        override fun findUri(key: String): String? = MediaStoreCollectionKind.entries.firstNotNullOfOrNull { kind ->
            queryCollection(collectionUri(kind), key)?.uri?.toString()
        }

        override fun openInput(uri: String): InputStream = requireNotNull(resolver.openInputStream(Uri.parse(uri)))
        override fun openOutput(uri: String): OutputStream = requireNotNull(resolver.openOutputStream(Uri.parse(uri), "wt"))

        override fun publish(uri: String, displayName: String): Int = resolver.update(
            Uri.parse(uri), ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null,
        )

        override fun read(uri: String): MediaStoreRow? = read(Uri.parse(uri))

        override fun deleteIfPending(uri: String?) {
            if (uri == null) return
            read(uri)?.takeIf { it.pending }?.let { resolver.delete(it.uri, null, null) }
        }

        private fun read(uri: Uri): MediaStoreRow? = resolver.query(uri, PROJECTION, null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else MediaStoreRow(
                uri,
                c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)),
                c.getInt(c.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) != 0,
                c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
            )
        }

        private fun queryCollection(collection: Uri, key: String): MediaStoreRow? = resolver.query(
            collection,
            PROJECTION,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("${prefix(key)}%"),
            null,
        )?.use { c ->
            if (!c.moveToFirst()) null else {
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                read(ContentUris.withAppendedId(collection, id))
            }
        }

        private fun collectionUri(kind: MediaStoreCollectionKind): Uri = when (kind) {
            MediaStoreCollectionKind.IMAGES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaStoreCollectionKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaStoreCollectionKind.DOWNLOADS -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        private fun stagingName(key: String, name: String) = "${prefix(key)}$name.part"
        private fun prefix(key: String) = ".camtransfer-$key-"

        private companion object { val PROJECTION = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE) }
    }

    private companion object {
        fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }

        suspend fun digest(open: () -> InputStream): String = withContext(Dispatchers.IO) {
            val hash = MessageDigest.getInstance("SHA-256")
            open().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            hash.hex()
        }

        const val READBACK_ATTEMPTS = 20
        const val READBACK_RETRY_DELAY_MS = 100L

        fun emit(
            intent: DownloadSinkIntent,
            event: CameraRuntimeEvent,
            outcome: CameraRuntimeOutcome,
            telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
            bytes: Long = intent.expectedBytes,
        ) {
            val context = intent.telemetryContext ?: return
            telemetry.emitSafely(
                CameraRuntimeLogEvent.create(
                    event = event,
                    context = context,
                    owner = CameraRuntimeOwner.MEDIA_STORE,
                    evidence = CameraRuntimeLogEvidence(outcome = outcome, bytes = bytes),
                    correlations = intent.telemetryCorrelations,
                ),
            )
        }
        fun compatibleMime(expected: String, actual: String): Boolean {
            val normalizedExpected = expected.trim().lowercase()
            val normalizedActual = actual.trim().lowercase()
            if (normalizedExpected == normalizedActual) return true
            return normalizedExpected in HEIF_MIME_TYPES && normalizedActual in HEIF_MIME_TYPES
        }
        fun normalizedName(value: String): String = value.trim()
        fun compatibleDisplayName(expected: String, actual: String): Boolean {
            val expectedName = normalizedName(expected)
            val actualName = normalizedName(actual)
            if (expectedName == actualName) return true
            val dot = expectedName.lastIndexOf('.')
            val base = if (dot > 0) expectedName.substring(0, dot) else expectedName
            val extension = if (dot > 0) expectedName.substring(dot) else ""
            if (extension.lowercase() in HEIF_EXTENSIONS &&
                actualName.equals("$expectedName.heif", ignoreCase = true)
            ) {
                return true
            }
            return actualName.matches(
                Regex("${Regex.escape(base)} \\([1-9][0-9]*\\)${Regex.escape(extension)}"),
            )
        }
        private val HEIF_EXTENSIONS = setOf(".heic", ".heif", ".hif")
        private val HEIF_MIME_TYPES = setOf("image/heif", "image/heic")
    }
}

internal data class MediaStoreRow(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val pending: Boolean,
    val size: Long,
)

internal interface MediaStoreProvider {
    fun insert(intent: DownloadSinkIntent): Uri
    fun find(intent: DownloadSinkIntent, descriptor: String?): MediaStoreRow?
    fun findUri(key: String): String?
    fun openOutput(uri: String): OutputStream
    fun openInput(uri: String): InputStream
    fun publish(uri: String, displayName: String): Int
    fun read(uri: String): MediaStoreRow?
    fun deleteIfPending(uri: String?)
}
