package com.camtransfer.runtime

import com.camtransfer.gallery.CameraGallerySession
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

sealed interface CameraRuntimeCommandResult {
    data class Completed(
        val commandID: UUID,
        val resultReference: String?,
    ) : CameraRuntimeCommandResult

    data class Replayed(
        val originalCommandID: UUID,
        val resultReference: String?,
    ) : CameraRuntimeCommandResult

    data class FingerprintConflict(
        val existingCommandID: UUID,
    ) : CameraRuntimeCommandResult

    data class Failed(
        val commandID: UUID,
        val issueID: UUID,
        val error: Throwable,
    ) : CameraRuntimeCommandResult
}

interface CameraSessionRuntime : Closeable {
    val snapshot: StateFlow<CameraRuntimeSnapshot>
    val gallerySession: StateFlow<CameraGallerySession?>
    fun requestConnectionCancellation()
    fun notifyTransportLost(networkHandle: Long)
    suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult
}
