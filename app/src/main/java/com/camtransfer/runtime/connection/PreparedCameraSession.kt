package com.camtransfer.runtime.connection

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PreparedCameraSession internal constructor(
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    internal val operations: CameraTransportOperations,
    private val cleanup: suspend (String) -> Unit,
) {
    private val cleanupMutex = Mutex()
    private var cleanupStarted = false

    suspend fun close(reason: String) {
        cleanupMutex.withLock {
            if (cleanupStarted) return
            cleanupStarted = true
        }
        cleanup(reason)
    }

    companion object {
        internal fun forTesting(cleanup: suspend () -> Unit): PreparedCameraSession = PreparedCameraSession(
            identity = CameraSessionIdentity(UUID.randomUUID(), "test-camera", CameraTransportKind.WIFI_PTP, 1),
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = UnsupportedTestOperations,
            cleanup = { cleanup() },
        )
    }
}

private object UnsupportedTestOperations : CameraTransportOperations {
    override suspend fun queryCatalog(context: CameraCommandContext, query: CameraCatalogQuery): CameraCatalogSnapshot =
        error("test-only PreparedCameraSession has no Catalog operations")
    override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
    override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun writeOriginal(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED
    override suspend fun close(reason: String): PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED
}
