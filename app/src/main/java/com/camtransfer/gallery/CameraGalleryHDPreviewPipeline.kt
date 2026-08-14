package com.camtransfer.gallery

import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraDecodedState
import com.camtransfer.media.CameraPreviewVariant
import com.camtransfer.runtime.CameraCatalogIdentity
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
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    telemetryContext: CameraRuntimeTelemetryContext? = null,
) {
    private val telemetryContext = telemetryContext ?: run {
        require(telemetry === CameraRuntimeTelemetrySink.NONE) {
            "HD preview telemetry requires the owning Runtime context"
        }
        CameraRuntimeTelemetryContext.noSession(CameraRuntimeExecutionState.GALLERY_READY)
    }

    init {
        if (telemetryContext != null) {
            require(telemetryContext.sessionID.value == catalogIdentity.sessionID.toString()) {
                "HD preview telemetry context belongs to another session"
            }
        }
    }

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
            telemetry.emitSafely(
                previewEvent(
                    event = CameraRuntimeEvent.HD_PREVIEW_ENCODED,
                    handle = handle,
                    outcome = CameraRuntimeOutcome.SUCCESS,
                    bytes = bytes.size.toLong(),
                )
            )
            val decoded = decodeRuntime.decode(
                catalogIdentity,
                media,
                CameraPreviewVariant.HIGH_DEFINITION,
                bytes,
            )
            if (decoded is CameraDecodedState.Failed) {
                telemetry.emitSafely(
                    previewEvent(
                        event = CameraRuntimeEvent.HD_PREVIEW_FAILED,
                        handle = handle,
                        outcome = CameraRuntimeOutcome.FAILED,
                        errorType = CameraRuntimeDiagnosticCode.of(decoded.kind.name),
                    )
                )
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
                telemetry.emitSafely(
                    previewEvent(
                        event = CameraRuntimeEvent.HD_PREVIEW_FAILED,
                        handle = handle,
                        outcome = CameraRuntimeOutcome.FAILED,
                        errorType = CameraRuntimeDiagnosticCode.of("DEGRADED_DECODE"),
                    )
                )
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
            val published = stateMutex.withLock {
                if (!isAdmittedLocked(expectedFocus)) {
                    clearLoadingLocked(handle)
                    return@withLock false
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
                true
            }
            if (published) {
                telemetry.emitSafely(
                    previewEvent(
                        event = CameraRuntimeEvent.HD_PREVIEW_DECODED,
                        handle = handle,
                        outcome = CameraRuntimeOutcome.SUCCESS,
                        bytes = bytes.size.toLong(),
                    )
                )
            }
            false
        } catch (cancelled: CancellationException) {
            stateMutex.withLock { clearLoadingLocked(handle) }
            throw cancelled
        } catch (error: Throwable) {
            val disposition = classifyFailure(error)
            val terminal = disposition == CameraGalleryHDPreviewFailureDisposition.TERMINAL
            telemetry.emitSafely(
                previewEvent(
                    event = CameraRuntimeEvent.HD_PREVIEW_FAILED,
                    handle = handle,
                    outcome = CameraRuntimeOutcome.FAILED,
                    errorType = CameraRuntimeDiagnosticCode.of("ENCODED_READ_FAILED"),
                    retryDisposition = CameraRuntimeDiagnosticCode.of(disposition.name),
                )
            )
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

    private fun previewEvent(
        event: CameraRuntimeEvent,
        handle: Long,
        outcome: CameraRuntimeOutcome,
        bytes: Long? = null,
        errorType: CameraRuntimeDiagnosticCode? = null,
        retryDisposition: CameraRuntimeDiagnosticCode? = null,
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = telemetryContext,
        owner = CameraRuntimeOwner.HD_PREVIEW_PIPELINE,
        evidence = CameraRuntimeLogEvidence(
            handle = handle,
            outcome = outcome,
            bytes = bytes,
            errorType = errorType,
            retryDisposition = retryDisposition,
        ),
        correlations = CameraRuntimeCorrelationIDs(
            catalogID = CameraRuntimeCorrelationID.of(catalogIdentity.snapshotID.toString()),
        ),
    )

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
