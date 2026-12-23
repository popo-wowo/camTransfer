package com.camtransfer.media.wifi

import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.service.gallery.PtpCameraGallerySource

internal interface VendorWifiMediaPort {
    suspend fun loadCatalog()
    suspend fun fastInitialFiles(): List<CameraFile>
    suspend fun listFiles(): List<CameraFile>
    suspend fun resolveFile(handle: Int): CameraFile?
    suspend fun readThumbnail(handle: Int): ByteArray
    suspend fun readPreview(handle: Int): ByteArray
    suspend fun writeFile(
        handle: Int,
        mode: TransferDownloadMode,
        sink: CameraDownloadSink,
    ): Long

    suspend fun drainCancelledCommand(): PhysicalCleanupOutcome
    suspend fun close(reason: String): PhysicalCleanupOutcome
}

internal class PtpVendorWifiMediaPort(
    private val connection: PtpConnection,
    private val gallerySource: PtpCameraGallerySource,
    private val closeTransport: suspend (reason: String) -> Unit,
) : VendorWifiMediaPort {
    override suspend fun loadCatalog() {
        connection.loadCameraVendorGalleryObjectHandles()
    }

    override suspend fun fastInitialFiles(): List<CameraFile> = gallerySource.fastInitialFiles()

    override suspend fun listFiles(): List<CameraFile> = gallerySource.listFiles()

    override suspend fun resolveFile(handle: Int): CameraFile? = gallerySource.resolveFile(handle)

    override suspend fun readThumbnail(handle: Int): ByteArray = gallerySource.getThumbnail(handle)

    override suspend fun readPreview(handle: Int): ByteArray = gallerySource.getPreviewImage(handle)

    override suspend fun writeFile(
        handle: Int,
        mode: TransferDownloadMode,
        sink: CameraDownloadSink,
    ): Long = sink.withOutputStream { output ->
        gallerySource.writeFile(handle, mode, output)
    }

    override suspend fun drainCancelledCommand(): PhysicalCleanupOutcome {
        // PtpConnection performs blocking packet I/O inside its command mutex. Cancellation is
        // observed only after that I/O returns to a coroutine boundary, so the packet transaction
        // has already reached a safe boundary when Scheduler asks for drain confirmation.
        return if (connection.isConnected) PhysicalCleanupOutcome.DRAINED else PhysicalCleanupOutcome.CLOSED
    }

    override suspend fun close(reason: String): PhysicalCleanupOutcome {
        closeTransport(reason)
        return PhysicalCleanupOutcome.CLOSED
    }
}
