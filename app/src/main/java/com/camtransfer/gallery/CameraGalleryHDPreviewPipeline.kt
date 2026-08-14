package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraDecodedState
import com.camtransfer.media.CameraPreviewVariant
import com.camtransfer.runtime.CameraCatalogIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class CameraGalleryHDPreviewPipeline(
    private val catalogIdentity: CameraCatalogIdentity,
    private val loader: suspend (CameraMediaReference) -> ByteArray,
    private val isCurrentCatalog: () -> Boolean,
    private val classifyFailure: (Throwable) -> CameraGalleryHDPreviewFailureDisposition,
    private val onTerminalFailure: (CameraGalleryHDPreviewTerminalFailure) -> Unit,
    private val scope: CoroutineScope,
    private val decodeRuntime: CameraGalleryDecodeRuntime,
    maxCacheEntries: Int = DEFAULT_CACHE_ENTRIES,
) {
    private val lifecycleMutex = Mutex()
    private val stateMutex = Mutex()
    private val cache = CameraGalleryHDPreviewLruCache(maxCacheEntries)
    private val entries = linkedMapOf<Long, CameraGalleryHDPreviewLoadState>()
    private val _state = MutableStateFlow(CameraGalleryHDPreviewSnapshot(catalogIdentity))
    val state: StateFlow<CameraGalleryHDPreviewSnapshot> = _state.asStateFlow()

    @Volatile
    private var focus: CameraGalleryHDPreviewFocus? = null
    @Volatile
    private var suspended = false
    @Volatile
    private var terminalFailure: CameraGalleryHDPreviewTerminalFailure? = null
    private var pumpJob: Job? = null

    val loadedCacheSize: Int get() = cache.size

    fun cachedBytes(objectHandle: Long): ByteArray? = cache.get(objectHandle)

    suspend fun activate(nextFocus: CameraGalleryHDPreviewFocus) {
        validate(nextFocus)
        lifecycleMutex.withLock {
            if (terminalFailure != null) return
            if (focus == nextFocus && pumpJob?.isActive == true) return
            pumpJob?.cancelAndJoin()
            focus = nextFocus
            refreshCachedPriority(nextFocus)
            updateSnapshot()
            if (!suspended) startPump(nextFocus)
        }
    }

    suspend fun retry(objectHandle: Long) {
        lifecycleMutex.withLock {
            if (terminalFailure != null || suspended || pumpJob?.isActive == true) return
            val currentFocus = focus ?: return
            val media = listOfNotNull(currentFocus.current, currentFocus.next, currentFocus.previous)
                .firstOrNull { it.locator.objectHandle == objectHandle }
                ?: return
            startPump(currentFocus, listOf(media), retryFailed = true)
        }
    }

    suspend fun suspendLoading() {
        lifecycleMutex.withLock {
            suspended = true
            updateSnapshot()
            pumpJob?.cancelAndJoin()
            pumpJob = null
        }
    }

    suspend fun resume() {
        lifecycleMutex.withLock {
            if (terminalFailure != null || !suspended) return
            suspended = false
            updateSnapshot()
            focus?.let(::startPump)
        }
    }

    suspend fun cancelAndJoin() {
        lifecycleMutex.withLock {
            pumpJob?.cancelAndJoin()
            pumpJob = null
        }
    }

    private fun startPump(
        expectedFocus: CameraGalleryHDPreviewFocus,
        priority: List<CameraMediaReference> = expectedFocus.priority(),
        retryFailed: Boolean = false,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            for (media in priority) {
                if (!isAdmitted(expectedFocus)) return@launch
                val terminal = loadOne(expectedFocus, media, retryFailed)
                if (terminal) return@launch
            }
        }
        pumpJob = job
        job.start()
    }

    private suspend fun loadOne(
        expectedFocus: CameraGalleryHDPreviewFocus,
        media: CameraMediaReference,
        retryFailed: Boolean,
    ): Boolean {
        val handle = media.locator.objectHandle
        val shouldLoad = stateMutex.withLock {
            if (!isAdmittedLocked(expectedFocus)) return@withLock false
            cache.get(handle)?.let {
                val loaded = entries[handle] as? CameraGalleryHDPreviewLoadState.Loaded
                if (loaded?.displayMetadata == media.displayMetadata) {
                    entries[handle] = loaded
                    publishLocked()
                    return@withLock false
                }
                entries[handle] = CameraGalleryHDPreviewLoadState.Loading
                publishLocked()
                return@withLock true
            }
            when (entries[handle]) {
                CameraGalleryHDPreviewLoadState.Loading,
                is CameraGalleryHDPreviewLoadState.Loaded,
                -> return@withLock false
                is CameraGalleryHDPreviewLoadState.Failed -> if (!retryFailed) return@withLock false
                null -> Unit
            }
            entries[handle] = CameraGalleryHDPreviewLoadState.Loading
            publishLocked()
            true
        }
        if (!shouldLoad) return false

        return try {
            val bytes = cache.get(handle) ?: loader(media)
            val decoded = decodeRuntime.decode(
                catalogIdentity,
                media,
                CameraPreviewVariant.HIGH_DEFINITION,
                bytes,
            )
            if (decoded is CameraDecodedState.Failed) {
                stateMutex.withLock {
                    if (!isAdmittedLocked(expectedFocus)) {
                        clearLoadingLocked(handle)
                        return@withLock
                    }
                    entries[handle] = CameraGalleryHDPreviewLoadState.Failed(
                        message = decoded.message,
                        decodeFailureKind = decoded.kind,
                    )
                    publishLocked()
                }
                return false
            }
            if (decoded is CameraDecodedState.DegradedDecoded) {
                stateMutex.withLock {
                    if (isAdmittedLocked(expectedFocus)) {
                        entries[handle] = CameraGalleryHDPreviewLoadState.Failed(
                            message = "degraded decode cannot be published as Loaded",
                        )
                        publishLocked()
                    } else {
                        clearLoadingLocked(handle)
                    }
                }
                return false
            }
            val ready = decoded as CameraDecodedState.DecodedReady
            stateMutex.withLock {
                if (!isAdmittedLocked(expectedFocus)) {
                    clearLoadingLocked(handle)
                    return@withLock
                }
                cache.put(handle, bytes)?.let { evicted ->
                    if (entries[evicted] is CameraGalleryHDPreviewLoadState.Loaded) entries.remove(evicted)
                }
                entries[handle] = CameraGalleryHDPreviewLoadState.Loaded(
                    bytes = bytes.copyOf(),
                    decoded = ready.value,
                    displayMetadata = media.displayMetadata,
                )
                publishLocked()
            }
            false
        } catch (cancelled: CancellationException) {
            stateMutex.withLock { clearLoadingLocked(handle) }
            throw cancelled
        } catch (error: Throwable) {
            val terminal = classifyFailure(error) == CameraGalleryHDPreviewFailureDisposition.TERMINAL
            val newlyTerminal = stateMutex.withLock {
                if (!isAdmittedLocked(expectedFocus)) {
                    clearLoadingLocked(handle)
                    return@withLock null
                }
                entries[handle] = CameraGalleryHDPreviewLoadState.Failed(
                    message = error.message ?: error::class.java.simpleName,
                    terminal = terminal,
                )
                val failure = if (terminal && terminalFailure == null) {
                    CameraGalleryHDPreviewTerminalFailure(
                        catalogIdentity = catalogIdentity,
                        objectHandle = handle,
                        message = error.message ?: error::class.java.simpleName,
                        cause = error,
                    ).also { terminalFailure = it }
                } else {
                    null
                }
                publishLocked()
                failure
            }
            newlyTerminal?.let(onTerminalFailure)
            terminal
        }
    }

    private fun isAdmitted(expectedFocus: CameraGalleryHDPreviewFocus): Boolean =
        focus == expectedFocus && !suspended && terminalFailure == null && isCurrentCatalog()

    private fun isAdmittedLocked(expectedFocus: CameraGalleryHDPreviewFocus): Boolean =
        focus == expectedFocus && !suspended && terminalFailure == null && isCurrentCatalog()

    private fun validate(nextFocus: CameraGalleryHDPreviewFocus) {
        nextFocus.priority().forEach { media ->
            require(media.identity.cameraID == catalogIdentity.cameraID) {
                "HD preview media belongs to another camera"
            }
            require(media.locator.sessionID == catalogIdentity.sessionID) {
                "HD preview media belongs to a stale session"
            }
        }
    }

    private suspend fun refreshCachedPriority(nextFocus: CameraGalleryHDPreviewFocus) {
        stateMutex.withLock {
            nextFocus.priority().asReversed().forEach { media ->
                val handle = media.locator.objectHandle
                cache.get(handle)?.let {
                    val loaded = entries[handle] as? CameraGalleryHDPreviewLoadState.Loaded
                    if (loaded != null) entries[handle] = loaded
                }
            }
        }
    }

    private fun clearLoadingLocked(handle: Long) {
        if (entries[handle] == CameraGalleryHDPreviewLoadState.Loading) {
            entries.remove(handle)
            publishLocked()
        }
    }

    private suspend fun updateSnapshot() = stateMutex.withLock { publishLocked() }

    private fun publishLocked() {
        _state.value = CameraGalleryHDPreviewSnapshot(
            catalogIdentity = catalogIdentity,
            focus = focus,
            entries = entries.toMap(),
            suspended = suspended,
            terminal = terminalFailure != null,
            terminalFailure = terminalFailure,
        )
    }

    private companion object {
        const val DEFAULT_CACHE_ENTRIES = 30
    }
}
