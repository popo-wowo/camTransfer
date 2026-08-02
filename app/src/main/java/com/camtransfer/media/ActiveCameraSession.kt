package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ActiveCameraSession private constructor(
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    private val scheduler: CameraMediaScheduler,
) {
    val catalogGateway: CatalogMediaGateway = scheduler.catalogGateway
    val galleryGateway: GalleryMediaGateway = scheduler.galleryGateway
    val downloadGateway: DownloadMediaGateway = scheduler.downloadGateway

    private val closeMutex = Mutex()
    private var closeOutcome: PhysicalCleanupOutcome? = null

    suspend fun close(reason: String): PhysicalCleanupOutcome = closeMutex.withLock {
        closeOutcome ?: scheduler.close(reason).also { closeOutcome = it }
    }

    companion object {
        internal fun create(
            identity: CameraSessionIdentity,
            capabilities: CameraMediaCapabilities,
            operations: CameraTransportOperations,
        ): ActiveCameraSession {
            val scheduler = CameraMediaScheduler(identity, capabilities, operations)
            return ActiveCameraSession(identity, capabilities, scheduler)
        }
    }
}
