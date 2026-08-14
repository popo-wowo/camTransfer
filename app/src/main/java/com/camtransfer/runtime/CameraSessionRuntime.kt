package com.camtransfer.runtime

import com.camtransfer.gallery.CameraGallerySession
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryPresentation
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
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
    val galleryPresentation: StateFlow<CameraGalleryPresentation>
        get() = MutableStateFlow(CameraGalleryPresentation.empty())
    val galleryIntents: StateFlow<CameraGalleryIntentGateway?>
        get() = MutableStateFlow(null)
    @Deprecated("Runtime-internal compatibility only; UI must use galleryPresentation")
    val gallerySession: StateFlow<CameraGallerySession?>
    fun requestConnectionCancellation()
    fun notifyTransportLost(networkHandle: Long)
    suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult
}
