package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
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
    val cache: Map<Long, ByteArray> = emptyMap(),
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
    private val isTerminalFailure: (Throwable) -> Boolean = { false },
    private val onTerminalFailure: suspend (CameraGalleryThumbnailTerminalFailure) -> Unit = {},
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(CameraGalleryThumbnailPipelineState())
    val state: StateFlow<CameraGalleryThumbnailPipelineState> = _state.asStateFlow()

    private var pending: ViewportRequest? = null
    private var workerJob: Job? = null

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
            if (_state.value.fence != fence) {
                // A Catalog snapshot is a new membership boundary. Nothing from
                // the previous snapshot may be rendered under the new one.
                _state.value = CameraGalleryThumbnailPipelineState(
                    fence = fence,
                    isSuspended = _state.value.isSuspended,
                )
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
                        handle in _state.value.loadedHandles || handle in _state.value.failedHandles
                    }
                    if (alreadyDone) continue
                    mutex.withLock {
                        _state.value = _state.value.copy(inFlightHandle = handle)
                    }

                    val bytes = try {
                        gateway.readThumbnail(media)
                    } catch (cancelled: CancellationException) {
                        mutex.withLock {
                            _state.value = _state.value.copy(inFlightHandle = null)
                        }
                        throw cancelled
                    } catch (error: Throwable) {
                        val terminal = mutex.withLock {
                            val current = _state.value.fence == request.fence &&
                                isFenceCurrent(request.fence)
                            if (!current) {
                                _state.value = _state.value.copy(inFlightHandle = null)
                                null
                            } else if (isTerminalFailure(error)) {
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
                            } else {
                                _state.value = _state.value.copy(
                                    inFlightHandle = null,
                                    failedHandles = _state.value.failedHandles + handle,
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

                    mutex.withLock {
                        val current = _state.value.fence == request.fence &&
                            isFenceCurrent(request.fence)
                        _state.value = if (current) {
                            _state.value.copy(
                                inFlightHandle = null,
                                loadedHandles = _state.value.loadedHandles + handle,
                                cache = _state.value.cache + (handle to bytes),
                            )
                        } else {
                            _state.value.copy(inFlightHandle = null)
                        }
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

    private data class ViewportRequest(
        val fence: CameraGalleryThumbnailFence,
        val media: List<CameraMediaReference>,
    )
}
