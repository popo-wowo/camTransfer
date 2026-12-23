package com.camtransfer.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.camtransfer.media.CameraDecodedState
import com.camtransfer.media.CameraDecodeFailureKind
import com.camtransfer.media.CameraEncodedValidation
import com.camtransfer.media.CameraPreviewPayloadValidator
import com.camtransfer.media.CameraPreviewVariant
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.runtime.CameraCatalogIdentity
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class CameraDecodedImage(val value: Any) {
    fun bitmapOrNull(): Bitmap? = value as? Bitmap

    internal val memoryBytes: Long
        get() = when (value) {
            is Bitmap -> value.allocationByteCount.toLong()
            is ByteArray -> value.size.toLong()
            else -> 1L
        }
}

private data class CameraGalleryDecodedCacheKey(
    val cameraID: String,
    val sessionID: java.util.UUID,
    val catalogGeneration: Long,
    val objectHandle: Long,
    val variant: CameraPreviewVariant,
    val displayMetadata: CameraMediaDisplayMetadata,
)

class CameraGalleryDecodeRuntime(
    private val decoder: suspend (ByteArray, CameraPreviewVariant) -> CameraDecodedImage?,
    private val isCurrentCatalog: (CameraCatalogIdentity) -> Boolean,
    scope: CoroutineScope? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val maxCacheEntries: Int = DEFAULT_CACHE_ENTRIES,
    private val displayTransformer: (
        CameraDecodedImage,
        CameraMediaDisplayMetadata,
        CameraPreviewVariant,
        ByteArray,
    ) -> CameraDecodedImage = { decoded, _, _, _ -> decoded },
    private val maxCacheBytes: Long = DEFAULT_CACHE_BYTES,
) {
    init {
        require(maxCacheEntries > 0) { "maxCacheEntries must be positive" }
        require(maxCacheBytes > 0) { "maxCacheBytes must be positive" }
    }

    private val mutex = Mutex()
    private val ownedJob = if (scope == null) SupervisorJob() else null
    private val executionScope = scope ?: CoroutineScope(requireNotNull(ownedJob) + dispatcher)
    private val cache = LinkedHashMap<CameraGalleryDecodedCacheKey, CameraDecodedImage>(
        maxCacheEntries,
        0.75f,
        true,
    )
    private val inFlight = mutableMapOf<CameraGalleryDecodedCacheKey, Deferred<CameraDecodedState<CameraDecodedImage>>>()

    suspend fun decode(
        catalog: CameraCatalogIdentity,
        objectHandle: Long,
        variant: CameraPreviewVariant,
        encoded: ByteArray,
    ): CameraDecodedState<CameraDecodedImage> {
        return decode(catalog, objectHandle, CameraMediaDisplayMetadata(), variant, encoded)
    }

    suspend fun decode(
        catalog: CameraCatalogIdentity,
        media: CameraMediaReference,
        variant: CameraPreviewVariant,
        encoded: ByteArray,
    ): CameraDecodedState<CameraDecodedImage> = decode(
        catalog = catalog,
        objectHandle = media.locator.objectHandle,
        displayMetadata = media.displayMetadata,
        variant = variant,
        encoded = encoded,
    )

    private suspend fun decode(
        catalog: CameraCatalogIdentity,
        objectHandle: Long,
        displayMetadata: CameraMediaDisplayMetadata,
        variant: CameraPreviewVariant,
        encoded: ByteArray,
    ): CameraDecodedState<CameraDecodedImage> {
        val key = key(catalog, objectHandle, variant, displayMetadata)
        if (!isCurrentCatalog(catalog)) return staleFailure()
        val (task, created) = mutex.withLock {
            cache[key]?.let { return CameraDecodedState.DecodedReady(it) }
            inFlight[key]?.let { return@withLock it to false }
            executionScope.async(dispatcher) { decodeOne(catalog, key, encoded.copyOf()) }
                .also { inFlight[key] = it } to true
        }
        return try {
            task.await()
        } finally {
            if (created) mutex.withLock { if (inFlight[key] === task) inFlight.remove(key) }
        }
    }

    suspend fun cached(
        catalog: CameraCatalogIdentity,
        objectHandle: Long,
        variant: CameraPreviewVariant,
    ): CameraDecodedImage? {
        if (!isCurrentCatalog(catalog)) return null
        return mutex.withLock { cache[key(catalog, objectHandle, variant)] }
    }

    suspend fun cacheDegraded(
        catalog: CameraCatalogIdentity,
        objectHandle: Long,
        variant: CameraPreviewVariant,
        state: CameraDecodedState.DegradedDecoded,
    ): Boolean = false

    suspend fun cancelAndJoin() {
        val tasks = mutex.withLock {
            inFlight.values.toList().also {
                inFlight.clear()
                cache.clear()
            }
        }
        tasks.forEach { it.cancelAndJoin() }
        ownedJob?.cancelAndJoin()
    }

    private suspend fun decodeOne(
        catalog: CameraCatalogIdentity,
        key: CameraGalleryDecodedCacheKey,
        encoded: ByteArray,
    ): CameraDecodedState<CameraDecodedImage> {
        when (val validation = CameraPreviewPayloadValidator.validate(encoded)) {
            is CameraEncodedValidation.Incomplete -> return CameraDecodedState.Failed(
                CameraDecodeFailureKind.ENCODED_INCOMPLETE,
                validation.reason,
            )
            is CameraEncodedValidation.Unsupported -> return CameraDecodedState.Failed(
                CameraDecodeFailureKind.ENCODED_UNSUPPORTED,
                validation.reason,
            )
            is CameraEncodedValidation.Complete -> Unit
        }
        if (!isCurrentCatalog(catalog)) return staleFailure()
        val decoded = try {
            decoder(encoded, key.variant)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OutOfMemoryError) {
            return CameraDecodedState.Failed(
                CameraDecodeFailureKind.OUT_OF_MEMORY,
                error.message ?: "image decode ran out of memory",
                error,
            )
        } catch (error: Throwable) {
            return CameraDecodedState.Failed(
                CameraDecodeFailureKind.DECODE_EXCEPTION,
                error.message ?: error::class.java.simpleName,
                error,
            )
        } ?: return CameraDecodedState.Failed(
            CameraDecodeFailureKind.DECODER_RETURNED_NULL,
            "image decoder returned null",
        )
        val transformed = try {
            displayTransformer(decoded, key.displayMetadata, key.variant, encoded)
        } catch (error: OutOfMemoryError) {
            return CameraDecodedState.Failed(
                CameraDecodeFailureKind.OUT_OF_MEMORY,
                error.message ?: "image display transform ran out of memory",
                error,
            )
        } catch (error: Throwable) {
            return CameraDecodedState.Failed(
                CameraDecodeFailureKind.DECODE_EXCEPTION,
                error.message ?: error::class.java.simpleName,
                error,
            )
        }
        if (!isCurrentCatalog(catalog)) return staleFailure()
        mutex.withLock {
            if (!isCurrentCatalog(catalog)) return staleFailure()
            cache[key] = transformed
            var retainedBytes = cache.values.sumOf { it.memoryBytes }
            while (cache.size > maxCacheEntries || retainedBytes > maxCacheBytes) {
                retainedBytes -= requireNotNull(cache.remove(cache.keys.first())).memoryBytes
            }
        }
        return CameraDecodedState.DecodedReady(transformed)
    }

    private fun staleFailure() = CameraDecodedState.Failed(
        CameraDecodeFailureKind.STALE_PUBLICATION,
        "decoded result belongs to a stale Gallery catalog",
    )

    private fun key(
        catalog: CameraCatalogIdentity,
        objectHandle: Long,
        variant: CameraPreviewVariant,
        displayMetadata: CameraMediaDisplayMetadata = CameraMediaDisplayMetadata(),
    ) = CameraGalleryDecodedCacheKey(
        cameraID = catalog.cameraID,
        sessionID = catalog.sessionID,
        catalogGeneration = catalog.catalogGeneration,
        objectHandle = objectHandle,
        variant = variant,
        displayMetadata = displayMetadata,
    )

    companion object {
        const val DEFAULT_CACHE_ENTRIES = 1000
        const val DEFAULT_CACHE_BYTES = 32L * 1024L * 1024L

        fun platform(
            scope: CoroutineScope,
            isCurrentCatalog: (CameraCatalogIdentity) -> Boolean,
        ) = CameraGalleryDecodeRuntime(
            decoder = { bytes, variant ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val maxDecodedSide = when (variant) {
                    CameraPreviewVariant.THUMBNAIL -> THUMBNAIL_MAX_DECODED_SIDE
                    CameraPreviewVariant.HIGH_DEFINITION -> HD_MAX_DECODED_SIDE
                }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDecodedSide) sample *= 2
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )?.let { bitmap ->
                    CameraDecodedImage(bitmap)
                }
            },
            isCurrentCatalog = isCurrentCatalog,
            scope = scope,
            displayTransformer = { decoded, metadata, variant, encoded ->
                decoded.bitmapOrNull()?.let { bitmap ->
                    CameraDecodedImage(
                        CameraGalleryBitmapDisplayTransformer.transform(bitmap, metadata, variant, encoded),
                    )
                } ?: decoded
            },
        )

        private const val THUMBNAIL_MAX_DECODED_SIDE = 512
        private const val HD_MAX_DECODED_SIDE = 2048
    }
}
