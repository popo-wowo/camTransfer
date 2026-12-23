package com.camtransfer.gallery

import com.camtransfer.catalog.CameraGallerySnapshot
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraMediaFailureDisposition
import com.camtransfer.media.CameraMediaTransportFailurePolicy
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CameraGalleryMode {
    THUMBNAILS,
    HIGH_DEFINITION_PREVIEW,
}

internal class CameraGallerySession(
    snapshot: CameraGallerySnapshot,
    gateway: GalleryMediaGateway,
    private val isCurrentCatalog: (CameraCatalogIdentity) -> Boolean,
    private val requestDisconnect: suspend (reason: String) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    decodeRuntime: CameraGalleryDecodeRuntime? = null,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    private val telemetryContext: CameraRuntimeTelemetryContext? = null,
) {
    @Volatile
    private var gateway: GalleryMediaGateway = gateway
    private val _currentSnapshot = MutableStateFlow(snapshot)
    val currentSnapshot: StateFlow<CameraGallerySnapshot> = _currentSnapshot.asStateFlow()
    val snapshot: CameraGallerySnapshot get() = _currentSnapshot.value
    private val ownedDecodeRuntime = decodeRuntime ?: CameraGalleryDecodeRuntime.platform(
        scope = scope,
        isCurrentCatalog = { isCurrentCatalog(this.snapshot.identity) },
    )
    @Volatile
    private var mode = CameraGalleryMode.THUMBNAILS
    val currentMode: CameraGalleryMode get() = mode

    private val thumbnailViewportStateLock = Any()
    private val thumbnailSubmissionMutex = Mutex()
    private var latestThumbnailViewport: List<CameraMediaReference> = emptyList()
    private var latestThumbnailViewportToken = 0L
    private val thumbnailPipeline = CameraGalleryThumbnailPipeline(
        gateway = object : GalleryMediaGateway {
            override val identity get() = this@CameraGallerySession.gateway.identity
            override suspend fun readObjectInfo(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readObjectInfo(media)
            override suspend fun readThumbnail(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readThumbnail(media)
            override suspend fun readPreview(media: CameraMediaReference) =
                this@CameraGallerySession.gateway.readPreview(media)
        },
        scope = scope,
        isFenceCurrent = { fence -> isCurrentCatalog(fence.catalog) },
        classifyFailure = { error ->
            if (CameraMediaTransportFailurePolicy.isFatal(error)) CameraMediaFailureDisposition.TERMINAL
            else CameraMediaFailureDisposition.RETRYABLE
        },
        onTerminalFailure = { requestDisconnect("gallery-thumbnail-transport-lost") },
        decodeRuntime = ownedDecodeRuntime,
        telemetry = telemetry,
    )
    private val hdPreviewPipeline = CameraGalleryHDPreviewPipeline(
        catalogIdentity = snapshot.identity,
        loader = { media -> this.gateway.readPreview(media) },
        isCurrentCatalog = { isCurrentCatalog(this.snapshot.identity) },
        classifyFailure = { error ->
            if (CameraMediaTransportFailurePolicy.isFatal(error)) CameraGalleryHDPreviewFailureDisposition.TERMINAL
            else CameraGalleryHDPreviewFailureDisposition.ITEM
        },
        onTerminalFailure = {
            scope.launch { requestDisconnect("gallery-hd-transport-lost") }
        },
        scope = scope,
        decodeRuntime = ownedDecodeRuntime,
        telemetry = telemetry,
        telemetryContext = telemetryContext,
    )

    val thumbnailPipelineState = thumbnailPipeline.state
    val hdPreviewPipelineState = hdPreviewPipeline.state

    init {
        require(snapshot.identity.sessionID == gateway.identity.sessionID) {
            "Gallery gateway belongs to a different session"
        }
        require(snapshot.identity.cameraID == gateway.identity.cameraID) {
            "Gallery gateway belongs to a different camera"
        }
    }

    fun replaceGateway(next: GalleryMediaGateway) {
        require(next.identity == gateway.identity) {
            "replacement Gallery gateway belongs to a stale session"
        }
        gateway = next
    }

    suspend fun submitThumbnailViewport(media: List<CameraMediaReference>) {
        mode = CameraGalleryMode.THUMBNAILS
        submitThumbnailViewportIfCurrent(stageThumbnailViewport(media))
    }

    suspend fun activateHighDefinitionFocus(focus: CameraGalleryHDPreviewFocus) {
        if (!containsFocus(focus)) return
        mode = CameraGalleryMode.HIGH_DEFINITION_PREVIEW
        hdPreviewPipeline.activate(focus)
    }

    private fun containsFocus(focus: CameraGalleryHDPreviewFocus): Boolean {
        val current = snapshot
        if (!isCurrentCatalog(current.identity)) return false
        val members = current.media.mapTo(HashSet()) { it.locator }
        return (listOfNotNull(focus.current, focus.previous, focus.next) + focus.visible).all {
            it.identity.cameraID == current.identity.cameraID && it.locator in members
        }
    }

    suspend fun suspendMediaPipelines() {
        suspendAndJoinAll()
    }

    suspend fun suspendAndJoinAll() {
        thumbnailPipeline.suspendAndJoin()
        hdPreviewPipeline.suspendLoading()
    }

    suspend fun closeThumbnailAdmission() {
        thumbnailPipeline.closeAdmission()
    }

    suspend fun activateOnlyHighDefinition(focus: CameraGalleryHDPreviewFocus) {
        if (!containsFocus(focus)) return
        mode = CameraGalleryMode.HIGH_DEFINITION_PREVIEW
        hdPreviewPipeline.activate(focus)
        hdPreviewPipeline.resume()
    }

    suspend fun resumeLatestThumbnailViewport() {
        mode = CameraGalleryMode.THUMBNAILS
        thumbnailPipeline.resume()
        val latestViewport = synchronized(thumbnailViewportStateLock) {
            latestThumbnailViewport
        }
        if (latestViewport.isNotEmpty()) {
            submitThumbnailViewport(latestViewport)
        }
    }

    suspend fun resumeMediaPipelines() {
        when (mode) {
            CameraGalleryMode.THUMBNAILS -> resumeLatestThumbnailViewport()
            CameraGalleryMode.HIGH_DEFINITION_PREVIEW -> hdPreviewPipeline.resume()
        }
    }

    suspend fun cancelMediaPipelines() {
        thumbnailPipeline.cancelAndJoin()
        hdPreviewPipeline.cancelAndJoin()
        ownedDecodeRuntime.cancelAndJoin()
    }

    fun publishSnapshot(next: CameraGallerySnapshot): Boolean {
        val submission = synchronized(thumbnailViewportStateLock) {
            val previous = snapshot
            val current = previous.identity
            if (next.identity != current || next.metadataRevision <= previous.metadataRevision ||
                next.media.size != previous.media.size || next.media.indices.any {
                    next.media[it].locator != previous.media[it].locator ||
                        next.media[it].identity.cameraID != current.cameraID
                }
            ) return false
            val previousViewport = latestThumbnailViewport
            val nextByLocator = next.media.associateBy { it.locator }
            val refreshedViewport = previousViewport.mapNotNull { item ->
                nextByLocator[item.locator]
            }
            val preservesViewport = refreshedViewport.size == previousViewport.size
            val displayMetadataChanged = preservesViewport && previousViewport.indices.any { index ->
                previousViewport[index].displayMetadata != refreshedViewport[index].displayMetadata
            }
            _currentSnapshot.value = next
            if (preservesViewport) latestThumbnailViewport = refreshedViewport
            if (displayMetadataChanged) {
                latestThumbnailViewportToken += 1
                ThumbnailViewportSubmission(
                    token = latestThumbnailViewportToken,
                    media = refreshedViewport,
                )
            } else {
                if (!preservesViewport && previousViewport.isNotEmpty()) {
                    latestThumbnailViewportToken += 1
                }
                null
            }
        }
        if (mode == CameraGalleryMode.THUMBNAILS && submission != null) {
            scope.launch {
                submitThumbnailViewportIfCurrent(submission)
            }
        }
        return true
    }

    private fun stageThumbnailViewport(media: List<CameraMediaReference>): ThumbnailViewportSubmission =
        synchronized(thumbnailViewportStateLock) {
            val current = snapshot
            val currentByLocator = current.media.associateBy { it.locator }
            val refreshed = media.mapNotNull { item ->
                currentByLocator[item.locator]?.takeIf { item.identity.cameraID == current.identity.cameraID }
            }
            latestThumbnailViewport = refreshed
            latestThumbnailViewportToken += 1
            ThumbnailViewportSubmission(
                token = latestThumbnailViewportToken,
                media = refreshed,
            )
        }

    private suspend fun submitThumbnailViewportIfCurrent(submission: ThumbnailViewportSubmission) {
        thumbnailSubmissionMutex.withLock {
            val currentSubmission = synchronized(thumbnailViewportStateLock) {
                if (latestThumbnailViewportToken != submission.token) return@synchronized null
                val current = snapshot
                val currentByLocator = current.media.associateBy { it.locator }
                val refreshed = submission.media.mapNotNull { item ->
                    currentByLocator[item.locator]
                }
                if (refreshed.size != submission.media.size) null else current.identity to refreshed
            }
            if (currentSubmission == null || mode != CameraGalleryMode.THUMBNAILS) return@withLock
            val (catalog, media) = currentSubmission
            thumbnailPipeline.submitViewport(
                CameraGalleryThumbnailFence(gateway.identity, catalog),
                media,
            )
        }
    }

    private data class ThumbnailViewportSubmission(
        val token: Long,
        val media: List<CameraMediaReference>,
    )

    suspend fun exit(reason: String) {
        requestDisconnect(reason)
    }

}
