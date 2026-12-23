package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraDecodedState
import com.camtransfer.media.CameraMediaFailureDisposition
import com.camtransfer.media.CameraPreviewVariant
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.util.LinkedHashMap
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CameraGalleryThumbnailFence(
    val session: CameraSessionIdentity,
    val catalog: CameraCatalogIdentity,
) {
    init {
        require(catalog.cameraID == session.cameraID) {
            "thumbnail Catalog fence belongs to another camera"
        }
        require(catalog.sessionID == session.sessionID) {
            "thumbnail Catalog fence belongs to another session"
        }
    }

    val snapshotID: UUID get() = catalog.snapshotID
}

data class CameraGalleryThumbnailTerminalFailure(
    val fence: CameraGalleryThumbnailFence,
    val objectHandle: Long,
    val cause: Throwable,
)

data class CameraGalleryThumbnailPipelineState(
    val fence: CameraGalleryThumbnailFence? = null,
    val loadedHandles: Set<Long> = emptySet(),
    val inFlightHandle: Long? = null,
    val failedHandles: Set<Long> = emptySet(),
    val retryableHandles: Set<Long> = emptySet(),
    val cache: Map<Long, ByteArray> = emptyMap(),
    val decodedCache: Map<Long, CameraDecodedImage> = emptyMap(),
    val decodedMetadata: Map<Long, CameraMediaDisplayMetadata> = emptyMap(),
    val isSuspended: Boolean = false,
    val isCancelled: Boolean = false,
    val terminalFailure: CameraGalleryThumbnailTerminalFailure? = null,
)

/**
 * Owns one serialized visible-thumbnail worker for one camera media session.
 *
 * The pipeline intentionally has no UI or Runtime dependency. Callers submit a
 * complete viewport snapshot; a newer submission replaces only pending work.
 * Every result is checked against the current camera/session/generation/catalog
 * and snapshot fence before it enters the cache.
 */
class CameraGalleryThumbnailPipeline(
    private val gateway: GalleryMediaGateway,
    private val scope: CoroutineScope,
    private val isFenceCurrent: (CameraGalleryThumbnailFence) -> Boolean,
    private val classifyFailure: (Throwable) -> CameraMediaFailureDisposition = {
        CameraMediaFailureDisposition.ITEM
    },
    private val onTerminalFailure: suspend (CameraGalleryThumbnailTerminalFailure) -> Unit = {},
    private val decodeRuntime: CameraGalleryDecodeRuntime,
    private val maxCacheEntries: Int = DEFAULT_CACHE_ENTRIES,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    private val maxEncodedCacheBytes: Long = DEFAULT_ENCODED_CACHE_BYTES,
    private val maxDecodedCacheBytes: Long = CameraGalleryDecodeRuntime.DEFAULT_CACHE_BYTES,
) {
    init {
        require(maxCacheEntries > 0) { "maxCacheEntries must be positive" }
        require(maxEncodedCacheBytes > 0) { "maxEncodedCacheBytes must be positive" }
        require(maxDecodedCacheBytes > 0) { "maxDecodedCacheBytes must be positive" }
    }

    private val mutex = Mutex()
    private val _state = MutableStateFlow(CameraGalleryThumbnailPipelineState())
    val state: StateFlow<CameraGalleryThumbnailPipelineState> = _state.asStateFlow()

    private var pending: ViewportRequest? = null
    private var workerJob: Job? = null
    private val cacheOrder = LinkedHashMap<Long, Unit>(maxCacheEntries, 0.75f, true)
    private val encodedCacheOrder = LinkedHashMap<Long, Unit>(maxCacheEntries, 0.75f, true)

    suspend fun submitViewport(
        fence: CameraGalleryThumbnailFence,
        media: List<CameraMediaReference>,
    ) {
        validateFence(fence)
        require(media.all { item ->
            item.identity.cameraID == fence.session.cameraID &&
                item.locator.sessionID == fence.session.sessionID
        }) { "thumbnail viewport contains media from another camera session" }
        val request = ViewportRequest(fence, media.distinctBy { it.locator.objectHandle })
        mutex.withLock {
            if (_state.value.isCancelled || _state.value.terminalFailure != null) return@withLock
            if (_state.value.fence?.sameCatalogGeneration(fence) != true) {
                // A Catalog snapshot is a new membership boundary. Nothing from
                // the previous snapshot may be rendered under the new one.
                _state.value = CameraGalleryThumbnailPipelineState(
                    fence = fence,
                    isSuspended = _state.value.isSuspended,
                )
                cacheOrder.clear()
                encodedCacheOrder.clear()
            } else if (_state.value.fence != fence) {
                _state.value = _state.value.copy(fence = fence)
            }
            request.media.forEach { item ->
                val handle = item.locator.objectHandle
                if (handle in _state.value.cache) encodedCacheOrder[handle] = Unit
                if (handle in _state.value.loadedHandles) {
                    cacheOrder[handle] = Unit
                    if (_state.value.decodedMetadata[handle] != item.displayMetadata) {
                        _state.value = _state.value.copy(
                            loadedHandles = _state.value.loadedHandles - handle,
                            decodedCache = _state.value.decodedCache - handle,
                            decodedMetadata = _state.value.decodedMetadata - handle,
                        )
                    }
                }
            }
            pending = request
            ensureWorkerLocked()
        }
    }

    suspend fun suspendAndJoin() {
        val job = mutex.withLock {
            _state.value = _state.value.copy(isSuspended = true)
            pending = null
            workerJob
        }
        job?.cancel()
        job?.join()
        mutex.withLock {
            workerJob = null
            _state.value = _state.value.copy(inFlightHandle = null)
        }
    }

    suspend fun closeAdmission() {
        mutex.withLock {
            _state.value = _state.value.copy(isSuspended = true)
            pending = null
            workerJob?.cancel()
        }
    }

    suspend fun resume() {
        mutex.withLock {
            check(!_state.value.isCancelled) { "thumbnail pipeline is cancelled" }
            check(_state.value.terminalFailure == null) { "thumbnail pipeline has terminal failure" }
            _state.value = _state.value.copy(isSuspended = false)
            ensureWorkerLocked()
        }
    }

    suspend fun cancelAndJoin() {
        val job = mutex.withLock {
            _state.value = _state.value.copy(isCancelled = true, isSuspended = true)
            pending = null
            workerJob
        }
        job?.cancel()
        job?.join()
        mutex.withLock {
            workerJob = null
            _state.value = _state.value.copy(inFlightHandle = null)
        }
    }

    private fun ensureWorkerLocked() {
        if (_state.value.isSuspended || _state.value.isCancelled ||
            _state.value.terminalFailure != null || pending == null || workerJob != null
        ) return
        workerJob = scope.launch { workerLoop() }
    }

    private suspend fun workerLoop() {
        try {
            while (true) {
                val request = mutex.withLock {
                    if (_state.value.isSuspended || _state.value.isCancelled ||
                        _state.value.terminalFailure != null
                    ) return@withLock null
                    pending.also { pending = null }
                } ?: return

                for (media in request.media) {
                    currentCoroutineContext().ensureActive()
                    val shouldStop = mutex.withLock {
                        pending != null || _state.value.fence != request.fence
                    }
                    if (shouldStop) break

                    val handle = media.locator.objectHandle
                    val alreadyDone = mutex.withLock {
                        val loadedWithCurrentMetadata =
                            handle in _state.value.loadedHandles &&
                                _state.value.decodedMetadata[handle] == media.displayMetadata
                        if (loadedWithCurrentMetadata) cacheOrder[handle] = Unit
                        loadedWithCurrentMetadata || handle in _state.value.failedHandles
                    }
                    if (alreadyDone) continue
                    mutex.withLock {
                        _state.value = _state.value.copy(inFlightHandle = handle)
                    }

                    val cachedBytes = mutex.withLock {
                        _state.value.cache[handle]?.copyOf()?.also { encodedCacheOrder[handle] = Unit }
                    }
                    val bytes = cachedBytes ?: try {
                        gateway.readThumbnail(media)
                    } catch (cancelled: CancellationException) {
                        mutex.withLock {
                            _state.value = _state.value.copy(inFlightHandle = null)
                        }
                        throw cancelled
                    } catch (error: Throwable) {
                        val disposition = classifyFailure(error)
                        telemetry.emitSafely(
                            thumbnailEvent(
                                event = CameraRuntimeEvent.THUMBNAIL_FAILED,
                                fence = request.fence,
                                handle = handle,
                                outcome = CameraRuntimeOutcome.FAILED,
                                errorType = CameraRuntimeDiagnosticCode.of("ENCODED_READ_FAILED"),
                                retryDisposition = CameraRuntimeDiagnosticCode.of(disposition.name),
                            )
                        )
                        val terminal = mutex.withLock {
                            val current = _state.value.fence?.sameCatalogGeneration(request.fence) == true &&
                                isFenceCurrent(request.fence)
                            if (!current) {
                                _state.value = _state.value.copy(inFlightHandle = null)
                                null
                            } else if (disposition == CameraMediaFailureDisposition.TERMINAL) {
                                val failure = CameraGalleryThumbnailTerminalFailure(
                                    fence = request.fence,
                                    objectHandle = handle,
                                    cause = error,
                                )
                                _state.value = _state.value.copy(
                                    inFlightHandle = null,
                                    terminalFailure = failure,
                                )
                                pending = null
                                failure
                            } else if (disposition == CameraMediaFailureDisposition.RETRYABLE) {
                                _state.value = _state.value.copy(
                                    inFlightHandle = null,
                                    retryableHandles = _state.value.retryableHandles + handle,
                                )
                                null
                            } else {
                                _state.value = _state.value.copy(
                                    inFlightHandle = null,
                                    failedHandles = _state.value.failedHandles + handle,
                                    retryableHandles = _state.value.retryableHandles - handle,
                                )
                                null
                            }
                        }
                        if (terminal != null) {
                            runCatching { onTerminalFailure(terminal) }
                            return
                        }
                        continue
                    }
                    telemetry.emitSafely(
                        thumbnailEvent(
                            event = CameraRuntimeEvent.THUMBNAIL_ENCODED,
                            fence = request.fence,
                            handle = handle,
                            outcome = CameraRuntimeOutcome.SUCCESS,
                            bytes = bytes.size.toLong(),
                        )
                    )

                    val decoded = decodeRuntime.decode(
                        request.fence.catalog,
                        media,
                        CameraPreviewVariant.THUMBNAIL,
                        bytes,
                    )
                    if (decoded !is CameraDecodedState.DecodedReady) {
                        val errorType = when (decoded) {
                            is CameraDecodedState.Failed -> decoded.kind.name
                            is CameraDecodedState.DegradedDecoded -> "DEGRADED_DECODE"
                            is CameraDecodedState.DecodedReady -> error("handled above")
                        }
                        telemetry.emitSafely(
                            thumbnailEvent(
                                event = CameraRuntimeEvent.THUMBNAIL_FAILED,
                                fence = request.fence,
                                handle = handle,
                                outcome = CameraRuntimeOutcome.FAILED,
                                errorType = CameraRuntimeDiagnosticCode.of(errorType),
                            )
                        )
                        mutex.withLock {
                            val current = _state.value.fence?.sameCatalogGeneration(request.fence) == true &&
                                isFenceCurrent(request.fence)
                            _state.value = if (current) {
                                _state.value.copy(
                                    inFlightHandle = null,
                                    failedHandles = _state.value.failedHandles + handle,
                                    retryableHandles = _state.value.retryableHandles - handle,
                                )
                            } else {
                                _state.value.copy(inFlightHandle = null)
                            }
                        }
                        continue
                    }

                    val published = mutex.withLock {
                        val current = _state.value.fence?.sameCatalogGeneration(request.fence) == true &&
                            isFenceCurrent(request.fence)
                        _state.value = if (current) {
                            cacheOrder.remove(handle)
                            cacheOrder[handle] = Unit
                            encodedCacheOrder.remove(handle)
                            encodedCacheOrder[handle] = Unit
                            // Encoded bytes are cheap to retain and expensive to
                            // fetch again. Bitmap pressure must not evict them.
                            val encodedCache = (_state.value.cache + (handle to bytes.copyOf())).toMutableMap()
                            var encodedBytes = encodedCache.values.sumOf { it.size.toLong() }
                            while (encodedCacheOrder.size > maxCacheEntries || encodedBytes > maxEncodedCacheBytes) {
                                val oldest = encodedCacheOrder.keys.first()
                                encodedCacheOrder.remove(oldest)
                                encodedBytes -= requireNotNull(encodedCache.remove(oldest)).size
                            }
                            val decodedCache = (_state.value.decodedCache + (handle to decoded.value)).toMutableMap()
                            var decodedBytes = decodedCache.values.sumOf { it.memoryBytes }
                            while (cacheOrder.size > maxCacheEntries || decodedBytes > maxDecodedCacheBytes) {
                                val oldest = cacheOrder.keys.first()
                                cacheOrder.remove(oldest)
                                decodedBytes -= decodedCache.remove(oldest)?.memoryBytes ?: 0L
                            }
                            val decodedMetadata = (_state.value.decodedMetadata + (handle to media.displayMetadata))
                                .filterKeys { it in decodedCache }
                            _state.value.copy(
                                inFlightHandle = null,
                                loadedHandles = decodedCache.keys.toSet(),
                                retryableHandles = _state.value.retryableHandles - handle,
                                cache = encodedCache,
                                decodedCache = decodedCache,
                                decodedMetadata = decodedMetadata,
                            )
                        } else {
                            _state.value.copy(inFlightHandle = null)
                        }
                        current
                    }
                    if (published) {
                        telemetry.emitSafely(
                            thumbnailEvent(
                                event = CameraRuntimeEvent.THUMBNAIL_DECODED,
                                fence = request.fence,
                                handle = handle,
                                outcome = CameraRuntimeOutcome.SUCCESS,
                                bytes = bytes.size.toLong(),
                            )
                        )
                    }
                }
            }
        } finally {
            mutex.withLock {
                workerJob = null
                if (_state.value.inFlightHandle != null) {
                    _state.value = _state.value.copy(inFlightHandle = null)
                }
                if (pending != null) ensureWorkerLocked()
            }
        }
    }

    private fun validateFence(fence: CameraGalleryThumbnailFence) {
        require(gateway.identity == fence.session) {
            "thumbnail gateway belongs to a different session/generation"
        }
    }

    private fun thumbnailEvent(
        event: CameraRuntimeEvent,
        fence: CameraGalleryThumbnailFence,
        handle: Long,
        outcome: CameraRuntimeOutcome,
        bytes: Long? = null,
        errorType: CameraRuntimeDiagnosticCode? = null,
        retryDisposition: CameraRuntimeDiagnosticCode? = null,
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(fence.session.sessionID.toString()),
            generation = fence.session.generation,
            executionState = CameraRuntimeExecutionState.GALLERY_READY,
        ),
        owner = CameraRuntimeOwner.THUMBNAIL_PIPELINE,
        evidence = CameraRuntimeLogEvidence(
            handle = handle,
            outcome = outcome,
            bytes = bytes,
            errorType = errorType,
            retryDisposition = retryDisposition,
        ),
        correlations = CameraRuntimeCorrelationIDs(
            catalogID = CameraRuntimeCorrelationID.of(fence.snapshotID.toString()),
        ),
    )

    private data class ViewportRequest(
        val fence: CameraGalleryThumbnailFence,
        val media: List<CameraMediaReference>,
    )

    private fun CameraGalleryThumbnailFence.sameCatalogGeneration(
        other: CameraGalleryThumbnailFence,
    ): Boolean = session == other.session &&
        catalog.cameraID == other.catalog.cameraID &&
        catalog.sessionID == other.catalog.sessionID &&
        catalog.catalogGeneration == other.catalog.catalogGeneration

    private companion object {
        const val DEFAULT_CACHE_ENTRIES = 1000
        const val DEFAULT_ENCODED_CACHE_BYTES = 32L * 1024L * 1024L
    }
}
