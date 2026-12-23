package com.camtransfer.download

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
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
    ): DownloadAllocation = Allocation(
        intent, requireNotNull(stagingStore.ownedFile(intent, stagingDescriptor)), provider, providerUri, telemetry,
    )

    override suspend fun cleanupVerified(intent: DownloadSinkIntent, stagingDescriptor: String?) {
        stagingStore.ownedFile(intent, stagingDescriptor)?.delete()
    }

    override suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation {
        val staging = stagingStore.ownedFile(intent, stagingDescriptor)
        val row = try {
            finalUri?.let(provider::find)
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
            val publishedUri = finalUri
            if (publishedUri == null || persistedPhase < DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED ||
                publishedUri != row.uri.toString() || intent.expectedBytes <= 0 || row.size != intent.expectedBytes ||
                !compatibleDisplayName(intent.displayName, row.displayName) ||
                !compatibleMime(intent.mimeType, row.mimeType) ||
                intent.verifiedHash.isNullOrBlank() || digest { provider.openInput(publishedUri) } != intent.verifiedHash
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
            (persistedPhase == DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED && finalUri == null) ||
            (finalUri != null && !MediaStorePending.matches(intent, finalUri, row))
        ) throw IOException("MediaStore publication outcome unknown")
        if (persistedPhase >= DownloadCommitJournalPhase.TRANSFER_VERIFIED &&
            staging != null && staging.isFile && intent.expectedBytes > 0 && staging.length() == intent.expectedBytes &&
            intent.verifiedHash != null && digest { staging.inputStream() } == intent.verifiedHash
        ) {
            return DownloadReconciliation.ResumeLocal(staging.path, row?.uri?.toString())
        }
        return DownloadReconciliation.Allocate
    }

    override suspend fun discard(intent: DownloadSinkIntent, stagingDescriptor: String?, providerUri: String?) {
        val staging = stagingStore.ownedFile(intent, stagingDescriptor) ?: return
        staging.delete()
        if (providerUri != null) provider.deleteIfPending(providerUri, intent)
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
        private var verifiedPendingName: String? = null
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
                // No persisted URI means no authority to reuse any existing row.
                provider.insert(intent).toString()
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
            verifiedPendingName = null
            try {
                val row = provider.find(uri)
                if (!MediaStorePending.matches(intent, uri, row)) {
                    throw IOException("Cannot verify pending MediaStore allocation")
                }
                currentCoroutineContext().ensureActive()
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
                verifiedPendingName = requireNotNull(row).displayName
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
            val pendingName = checkNotNull(verifiedPendingName) { "MediaStore copy must be verified before publication" }
            verifyStaging(expectedBytes)
            val updateCount = try {
                provider.publish(uri, intent.displayName, pendingName)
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
            providerUri?.let { provider.deleteIfPending(it, intent) }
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
            val configuredRelativePath = intent.relativePath.trim().trimEnd('/')
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, MediaStorePending.name(intent))
                put(MediaStore.MediaColumns.MIME_TYPE, intent.mimeType.trim().lowercase())
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    configuredRelativePath.ifBlank { target.relativePath },
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            return requireNotNull(resolver.insert(MediaStorePending.collection(intent), values))
        }

        override fun find(uri: String): MediaStoreRow? = read(uri)

        override fun openInput(uri: String): InputStream = requireNotNull(resolver.openInputStream(Uri.parse(uri)))
        override fun openOutput(uri: String): OutputStream = requireNotNull(resolver.openOutputStream(Uri.parse(uri), "wt"))

        override fun publish(uri: String, displayName: String, pendingName: String): Int = resolver.update(
            Uri.parse(uri), ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, OWNED_PENDING, arrayOf(context.packageName, pendingName),
        )

        override fun read(uri: String): MediaStoreRow? = read(Uri.parse(uri))

        override fun deleteIfPending(uri: String, intent: DownloadSinkIntent) {
            val row = read(uri) ?: return
            if (!MediaStorePending.matches(intent, uri, row)) return
            resolver.delete(row.uri, OWNED_PENDING, arrayOf(context.packageName, row.displayName))
        }

        private fun read(uri: Uri): MediaStoreRow? = resolver.query(uri, PROJECTION, null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)).toString() != uri.lastPathSegment) {
                return@use null
            }
            MediaStoreRow(
                uri,
                c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)),
                c.getInt(c.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) != 0,
                c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
                c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)) == context.packageName,
            )
        }

        private companion object {
            const val OWNED_PENDING = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND " +
                "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            val PROJECTION = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            )
        }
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
    val ownedByApp: Boolean = false,
)

internal interface MediaStoreProvider {
    fun insert(intent: DownloadSinkIntent): Uri
    fun find(uri: String): MediaStoreRow?
    fun openOutput(uri: String): OutputStream
    fun openInput(uri: String): InputStream
    fun publish(uri: String, displayName: String, pendingName: String): Int
    fun read(uri: String): MediaStoreRow?
    fun deleteIfPending(uri: String, intent: DownloadSinkIntent)
}

// A URI alone can outlive its allocation. Never search by name or open an unverified URI for writing.
internal object MediaStorePending {
    fun collection(intent: DownloadSinkIntent): Uri =
        when (MediaStoreCollectionPolicy.target(intent.displayName, intent.mimeType).collection) {
            MediaStoreCollectionKind.IMAGES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaStoreCollectionKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaStoreCollectionKind.DOWNLOADS -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

    fun name(intent: DownloadSinkIntent): String {
        // Android may replace FAT-reserved characters (e.g. the colon in batchID:ordinal).
        val allocation = "${intent.externalAllocationKey}\u0000${intent.displayName}".toByteArray()
        val token = MessageDigest.getInstance("SHA-256").digest(allocation).joinToString("") { "%02x".format(it) }
        return "camtransfer-$token"
    }

    fun matches(intent: DownloadSinkIntent, uri: String, row: MediaStoreRow?): Boolean {
        if (row == null || !row.pending || !row.ownedByApp || row.uri.toString() != uri) return false
        val id = row.uri.lastPathSegment?.toLongOrNull() ?: return false
        if (id <= 0 || ContentUris.withAppendedId(collection(intent), id) != row.uri) return false
        val legacy = ".camtransfer-${intent.externalAllocationKey}-${intent.displayName}.part"
        val expected = name(intent)
        if (row.displayName == expected || row.displayName == legacy) return true
        // Only an exact, MIME-derived suffix may be supplied by MediaProvider.
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(intent.mimeType.trim().lowercase())
            ?: return false
        return row.displayName == "$expected.$extension" || row.displayName == "$legacy.$extension"
    }
}
