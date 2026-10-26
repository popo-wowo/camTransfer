package com.camtransfer.runtime

import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryPresentation
import com.camtransfer.download.CameraDownloadProgress
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val EmptyGalleryPresentationFlow = MutableStateFlow(CameraGalleryPresentation.empty())
private val EmptyGalleryIntentFlow = MutableStateFlow<CameraGalleryIntentGateway?>(null)
private val EmptyNavigationEffectFlow = MutableStateFlow<CameraRuntimeNavigationEffect?>(null)
private val EmptyDownloadProgressFlow = MutableStateFlow<CameraDownloadProgress?>(null)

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

data class CameraWifiTransportBinding(
    val identity: CameraSessionIdentity,
    val networkHandle: Long,
)

interface CameraSessionRuntime : Closeable {
    val snapshot: StateFlow<CameraRuntimeSnapshot>
    val galleryPresentation: StateFlow<CameraGalleryPresentation>
        get() = EmptyGalleryPresentationFlow
    val galleryIntents: StateFlow<CameraGalleryIntentGateway?>
        get() = EmptyGalleryIntentFlow
    val navigationEffect: StateFlow<CameraRuntimeNavigationEffect?>
        get() = EmptyNavigationEffectFlow
    val downloadProgress: StateFlow<CameraDownloadProgress?>
        get() = EmptyDownloadProgressFlow
    fun requestConnectionCancellation()
    fun bindWifiTransport(binding: CameraWifiTransportBinding)
    fun notifyTransportLost(binding: CameraWifiTransportBinding)
    suspend fun setAppForeground(isForeground: Boolean) = Unit
    suspend fun prepareForServiceDestruction(stopCause: String) = Unit
    suspend fun acknowledgeNavigationEffect(effectID: Long) = Unit
    suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult
}
