package com.camtransfer.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.runtime.CameraDownloadState
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraRuntimeMediaKey
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import com.camtransfer.runtime.service.CameraRuntimeClient
import com.camtransfer.service.CameraConnectionIssue
import com.camtransfer.service.CameraConnectionAction
import com.camtransfer.service.CameraConnectionStep
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.service.CameraVendorPairedCameraStore
import com.camtransfer.service.TransferPausePolicy
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ConnectionState {
    IDLE,
    SCANNING,
    CONNECTING_BLE,
    WAITING_CAMERA_CONFIRMATION,
    PAIRED,
    CONNECTING_WIFI,
    CONNECTING_PTP,
    CONNECTED,
    ERROR,
}

class CameraPairingPreflightGate {
    var isAwaitingConfirmation: Boolean = false
        private set
    val issue: CameraConnectionIssue?
        get() = if (isAwaitingConfirmation) CameraConnectionIssue.cameraPairingModeRequired() else null

    fun requestConnection(hasRememberedPairing: Boolean): Boolean {
        if (hasRememberedPairing) return true
        isAwaitingConfirmation = true
        return false
    }

    fun confirmPairingMode(): Boolean {
        if (!isAwaitingConfirmation) return false
        isAwaitingConfirmation = false
        return true
    }
}

data class CameraRuntimeConnectionPresentation(
    val state: ConnectionState,
    val statusText: String,
    val error: String?,
    val currentBarrier: CameraConnectionBarrier?,
    val planRevision: Int?,
    val firstFailure: CameraConnectionFailure?,
    val connectionIssue: CameraConnectionIssue?,
    val galleryReady: Boolean,
) {
    fun withPairingPreflight(awaitingConfirmation: Boolean): CameraRuntimeConnectionPresentation =
        if (!awaitingConfirmation) this else copy(
            state = ConnectionState.ERROR,
            statusText = "请先将相机切换到配对注册模式",
            error = null,
            connectionIssue = CameraConnectionIssue.cameraPairingModeRequired(),
        )

    companion object {
        fun from(
            snapshot: CameraRuntimeSnapshot,
            hasRememberedPairing: Boolean,
        ): CameraRuntimeConnectionPresentation {
            val execution = snapshot.connection
            val failure = execution?.firstFailure
            val issue = failure?.toConnectionIssue() ?: snapshot.startupIssue
            val state = when {
                failure != null || snapshot.session is CameraSessionState.Failed -> ConnectionState.ERROR
                snapshot.session is CameraSessionState.TransportReady -> ConnectionState.CONNECTED
                snapshot.session is CameraSessionState.Disconnecting -> ConnectionState.CONNECTING_PTP
                snapshot.session is CameraSessionState.Connecting -> stateForBarrier(execution?.currentBarrier)
                hasRememberedPairing -> ConnectionState.PAIRED
                else -> ConnectionState.IDLE
            }
            val status = when {
                failure != null -> "连接失败：${failure.barrier.name}"
                snapshot.galleryReady -> "相机相册已就绪"
                snapshot.session is CameraSessionState.TransportReady -> "相机会话已连接，可读取相册"
                snapshot.session is CameraSessionState.Disconnecting -> "正在安全断开相机"
                snapshot.session is CameraSessionState.Connecting -> statusForBarrier(execution?.currentBarrier)
                hasRememberedPairing -> "相机已配对"
                else -> "尚未配对相机"
            }
            return CameraRuntimeConnectionPresentation(
                state = state,
                statusText = status,
                error = failure?.detail,
                currentBarrier = execution?.currentBarrier,
                planRevision = execution?.planRevision,
                firstFailure = failure,
                connectionIssue = issue,
                galleryReady = snapshot.galleryReady,
            )
        }

        private fun stateForBarrier(barrier: CameraConnectionBarrier?): ConnectionState = when (barrier) {
            CameraConnectionBarrier.DISCOVERING,
            CameraConnectionBarrier.IDENTITY_RESOLVED,
            -> ConnectionState.SCANNING
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            CameraConnectionBarrier.TRANSFER_AUTHORIZED,
            CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY,
            -> ConnectionState.CONNECTING_BLE
            CameraConnectionBarrier.WIFI_BOUND -> ConnectionState.CONNECTING_WIFI
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
            -> ConnectionState.CONNECTING_PTP
            null -> ConnectionState.CONNECTING_BLE
        }

        private fun statusForBarrier(barrier: CameraConnectionBarrier?): String = when (barrier) {
            CameraConnectionBarrier.DISCOVERING -> "正在发现相机"
            CameraConnectionBarrier.IDENTITY_RESOLVED -> "正在确认相机身份"
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> "正在连接相机蓝牙"
            CameraConnectionBarrier.TRANSFER_AUTHORIZED -> "正在获取传输授权"
            CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY -> "正在启动相机 Wi-Fi"
            CameraConnectionBarrier.WIFI_BOUND -> "正在连接相机 Wi-Fi"
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
            -> "正在建立相机会话"
            null -> "正在准备相机会话"
        }

        private fun CameraConnectionFailure.toConnectionIssue(): CameraConnectionIssue = when (kind) {
            CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY -> CameraConnectionIssue(
                phase = barrier.toConnectionStep().phase,
                step = barrier.toConnectionStep(),
                failure = com.camtransfer.service.CameraConnectionFailure.Unknown,
                title = "当前相机尚未受支持",
                detail = detail,
                primaryAction = CameraConnectionAction.ExportDiagnosticLog,
                secondaryAction = null,
            )
            CameraConnectionFailureKind.IDENTITY_MISMATCH -> CameraConnectionIssue.pairingRegistrationOutOfSync()
            CameraConnectionFailureKind.PAIRING_REJECTED,
            CameraConnectionFailureKind.BLE_DISCOVERY_FAILED,
            -> CameraConnectionIssue.cameraPairingModeRequired()
            CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING -> CameraConnectionIssue.pairingAckPending()
            CameraConnectionFailureKind.WIFI_BINDING_FAILED,
            CameraConnectionFailureKind.CAMERA_ACCESS_POINT_TIMEOUT,
            -> CameraConnectionIssue.wifiJoinTimeout()
            CameraConnectionFailureKind.PTP_TRANSPORT_FAILED,
            CameraConnectionFailureKind.PTP_INIT_REJECTED,
            CameraConnectionFailureKind.SESSION_NEGOTIATION_FAILED,
            -> CameraConnectionIssue.ptpNotReady()
            CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED,
            CameraConnectionFailureKind.CATALOG_VALIDATION_FAILED,
            -> CameraConnectionIssue.galleryLoadFailed()
            CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
            CameraConnectionFailureKind.STALE_GENERATION,
            CameraConnectionFailureKind.TRANSPORT_LOST,
            -> CameraConnectionIssue(
                phase = barrier.toConnectionStep().phase,
                step = barrier.toConnectionStep(),
                failure = com.camtransfer.service.CameraConnectionFailure.Unknown,
                title = "需要重置相机连接",
                detail = detail,
                primaryAction = CameraConnectionAction.ResetConnection,
            )
            CameraConnectionFailureKind.CANCELLED -> CameraConnectionIssue.unknown(barrier.toConnectionStep(), detail)
            CameraConnectionFailureKind.TIMEOUT -> when (barrier) {
                CameraConnectionBarrier.DISCOVERING,
                CameraConnectionBarrier.IDENTITY_RESOLVED,
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                -> CameraConnectionIssue.cameraPairingModeRequired()
                CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY,
                CameraConnectionBarrier.WIFI_BOUND,
                -> CameraConnectionIssue.wifiJoinTimeout()
                else -> CameraConnectionIssue.ptpNotReady()
            }
            else -> CameraConnectionIssue.unknown(barrier.toConnectionStep(), detail)
        }

        private fun CameraConnectionBarrier.toConnectionStep(): CameraConnectionStep = when (this) {
            CameraConnectionBarrier.DISCOVERING -> CameraConnectionStep.BleScan
            CameraConnectionBarrier.IDENTITY_RESOLVED -> CameraConnectionStep.RegistrationConsistencyCheck
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> CameraConnectionStep.ReconnectPairedBle
            CameraConnectionBarrier.TRANSFER_AUTHORIZED -> CameraConnectionStep.TransferAuthorization
            CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY -> CameraConnectionStep.ActivateCameraWifi
            CameraConnectionBarrier.WIFI_BOUND -> CameraConnectionStep.JoinCameraWifi
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            -> CameraConnectionStep.ConnectPtp
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
            -> CameraConnectionStep.ConfirmGalleryMode
        }
    }
}

class CameraRuntimeViewModel(app: Application) : AndroidViewModel(app) {
    private val client = CameraRuntimeClient(app)
    private val pairingStore = CameraVendorPairedCameraStore(app)
    private val transferPrefs = app.getSharedPreferences("camtransfer.transfer", 0)
    private val pairingPreflight = CameraPairingPreflightGate()
    private val _awaitingPairingPreflight = MutableStateFlow(false)

    val snapshot = client.snapshot
    val gallerySession = client.gallerySession

    private val _pairedCameras = MutableStateFlow<List<CameraVendorPairedCameraRecord>>(emptyList())
    val pairedCameras: StateFlow<List<CameraVendorPairedCameraRecord>> = _pairedCameras.asStateFlow()
    private val _selectedCameraId = MutableStateFlow<String?>(null)
    val selectedCameraId: StateFlow<String?> = _selectedCameraId.asStateFlow()
    val connectionPresentation = combine(snapshot, _pairedCameras, _awaitingPairingPreflight) { current, cameras, awaitingPreflight ->
        CameraRuntimeConnectionPresentation.from(current, cameras.isNotEmpty())
            .withPairingPreflight(awaitingPreflight)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        CameraRuntimeConnectionPresentation.from(snapshot.value, pairingStore.loadAll().isNotEmpty()),
    )
    val state = connectionPresentation.map { it.state }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectionPresentation.value.state)
    val statusText = connectionPresentation.map { it.statusText }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectionPresentation.value.statusText)
    val error = connectionPresentation.map { it.error }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectionPresentation.value.error)
    val connectionIssue = connectionPresentation.map { it.connectionIssue }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectionPresentation.value.connectionIssue)
    val activeStep = connectionPresentation.map { presentation ->
        when (presentation.currentBarrier) {
            CameraConnectionBarrier.DISCOVERING -> CameraConnectionStep.BleScan
            CameraConnectionBarrier.IDENTITY_RESOLVED -> CameraConnectionStep.RegistrationConsistencyCheck
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> CameraConnectionStep.ReconnectPairedBle
            CameraConnectionBarrier.TRANSFER_AUTHORIZED -> CameraConnectionStep.TransferAuthorization
            CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY -> CameraConnectionStep.ActivateCameraWifi
            CameraConnectionBarrier.WIFI_BOUND -> CameraConnectionStep.JoinCameraWifi
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            CameraConnectionBarrier.PTP_SESSION_OPENED,
            -> CameraConnectionStep.ConnectPtp
            CameraConnectionBarrier.FUNCTION_NEGOTIATED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
            -> CameraConnectionStep.ConfirmGalleryMode
            null -> null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val _preferCompressedDownloads = MutableStateFlow(
        transferPrefs.getBoolean("downloadCompressionEnabled", false),
    )
    val preferCompressedDownloads: StateFlow<Boolean> = _preferCompressedDownloads.asStateFlow()

    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items.asStateFlow()
    private val _downloadedItems = MutableStateFlow<List<TransferItem>>(emptyList())
    val downloadedItems: StateFlow<List<TransferItem>> = _downloadedItems.asStateFlow()
    private val _historyItems = MutableStateFlow<List<TransferItem>>(emptyList())
    val historyItems: StateFlow<List<TransferItem>> = _historyItems.asStateFlow()
    private val _isTransferring = MutableStateFlow(false)
    val isTransferring: StateFlow<Boolean> = _isTransferring.asStateFlow()
    private val transferHandlesByBatch = mutableMapOf<UUID, Set<Int>>()

    init {
        refreshPairedCameras()
        viewModelScope.launch {
            client.bind()
            client.snapshot.collect { current ->
                applyDownloadState(current.download)
            }
        }
    }

    fun connect() {
        if (!pairingPreflight.requestConnection(hasRememberedPairing = _pairedCameras.value.isNotEmpty())) {
            _awaitingPairingPreflight.value = true
            return
        }
        submitConnect(pairWhenMissing = false)
    }

    fun confirmPairingModeAndConnect() {
        if (pairingPreflight.isAwaitingConfirmation) pairingPreflight.confirmPairingMode()
        _awaitingPairingPreflight.value = false
        submitConnect(pairWhenMissing = true)
    }

    private fun submitConnect(pairWhenMissing: Boolean) {
        viewModelScope.launch {
            runCommandFlow(pairWhenMissing = pairWhenMissing)
        }
    }

    fun enterCameraAlbum() {
        viewModelScope.launch { runCommandFlow(pairWhenMissing = false) }
    }

    fun confirmCameraPairingSucceeded() {
        viewModelScope.launch {
            runConnectAndLoadGallery(CameraRuntimeCommand.ConfirmPairingAndConnect)
        }
    }

    fun retryConnection() = enterCameraAlbum()
    fun retryCurrentIssue() = enterCameraAlbum()

    fun disconnect() {
        viewModelScope.launch {
            client.send(CameraRuntimeCommand.Disconnect("user-disconnect"), "disconnect-user", "user-disconnect")
        }
    }

    fun resetConnectionForFreshPairing() {
        viewModelScope.launch {
            client.send(CameraRuntimeCommand.Disconnect("reset-pairing"), "disconnect-reset", "reset-pairing")
            pairingStore.clear()
            refreshPairedCameras()
        }
    }

    fun forgetPairing() {
        _selectedCameraId.value?.let(pairingStore::remove)
        refreshPairedCameras()
    }

    fun selectPairedCamera(cameraID: String) {
        pairingStore.select(cameraID)
        refreshPairedCameras()
    }

    fun renamePairedCamera(cameraID: String, name: String?) {
        pairingStore.renameLocalDisplayName(cameraID, name)
        refreshPairedCameras()
    }

    fun setPreferCompressedDownloads(enabled: Boolean) {
        transferPrefs.edit().putBoolean("downloadCompressionEnabled", enabled).apply()
        _preferCompressedDownloads.value = enabled
    }

    fun enqueue(
        files: List<CameraFile>,
        downloadMode: TransferDownloadMode = TransferDownloadMode.ORIGINAL,
    ) {
        val existing = _items.value.associateBy { it.file.info.handle }.toMutableMap()
        files.forEach { existing[it.info.handle] = TransferItem(it, downloadMode = downloadMode) }
        _items.value = existing.values.toList()
    }

    fun removePending(files: List<CameraFile>) {
        val handles = files.mapTo(mutableSetOf()) { it.info.handle }
        _items.value = _items.value.filterNot { it.file.info.handle in handles && it.state == TransferState.PENDING }
    }

    fun startTransfer(
        files: List<CameraFile>,
        downloadMode: TransferDownloadMode = TransferDownloadMode.ORIGINAL,
    ) {
        enqueue(files, downloadMode)
        startQueuedTransfer(downloadMode)
    }

    fun startQueuedTransfer(
        downloadMode: TransferDownloadMode = TransferDownloadMode.ORIGINAL,
    ) {
        if (_isTransferring.value) return
        val queued = _items.value.filter { it.state == TransferState.PENDING }
        if (queued.isEmpty()) return
        val gallery = gallerySession.value ?: return
        val mediaByHandle = gallery.snapshot.media.associateBy { it.locator.objectHandle.toInt() }
        val selectedMedia = queued.mapNotNull { mediaByHandle[it.file.info.handle] }
        if (selectedMedia.size != queued.size) return
        val batchID = UUID.randomUUID()
        _isTransferring.value = true
        _items.value = _items.value.map {
            if (it.file.info.handle in queued.map { queuedItem -> queuedItem.file.info.handle }.toSet()) {
                it.copy(state = TransferState.DOWNLOADING, downloadMode = downloadMode)
            } else it
        }
        viewModelScope.launch {
            val result = client.send(
                CameraRuntimeCommand.StartManualDownload(
                    batchID,
                    selectedMedia.map(CameraRuntimeMediaKey::forMedia),
                    when (downloadMode) {
                        TransferDownloadMode.ORIGINAL -> DownloadTransferMode.ORIGINAL
                        TransferDownloadMode.COMPRESSED -> DownloadTransferMode.COMPRESSED
                    },
                ),
                idempotencyKey = "manual-download:$batchID",
                payloadFingerprint = selectedMedia.joinToString("|") { CameraRuntimeMediaKey.forMedia(it) },
            )
            val selectedHandles = queued.mapTo(mutableSetOf()) { it.file.info.handle }
            if (result is CameraRuntimeCommandResult.Completed) {
                transferHandlesByBatch[batchID] = selectedHandles
            } else {
                _items.value = _items.value.map {
                    if (it.file.info.handle in selectedHandles) it.copy(state = TransferState.ERROR, progress = 0f) else it
                }
                _isTransferring.value = false
            }
        }
    }

    fun pauseTransfers(onPaused: (() -> Unit)? = null) {
        val batchID = when (val download = snapshot.value.download) {
            is CameraDownloadState.Active -> download.batchID
            is CameraDownloadState.Queued -> download.batchID
            is CameraDownloadState.Stopping -> download.batchID
            else -> null
        } ?: return
        viewModelScope.launch {
            val result = client.send(
                CameraRuntimeCommand.PauseDownload(batchID),
                idempotencyKey = "pause:$batchID",
                payloadFingerprint = batchID.toString(),
            )
            if (result is CameraRuntimeCommandResult.Completed) onPaused?.invoke()
        }
    }

    fun syncDownloadedFiles(files: List<CameraFile>) = Unit
    fun clearDownloadedCache() {
        _downloadedItems.value = emptyList()
        _historyItems.value = emptyList()
        _items.value = _items.value.filterNot { it.state == TransferState.DONE }
    }

    private suspend fun runCommandFlow(pairWhenMissing: Boolean) {
        val connectCommand = if (pairWhenMissing) {
            CameraRuntimeCommand.PairAndConnect
        } else {
            val cameraID = _selectedCameraId.value ?: pairingStore.load()?.cameraId
            if (cameraID == null) CameraRuntimeCommand.PairAndConnect else CameraRuntimeCommand.Connect(cameraID)
        }
        runConnectAndLoadGallery(connectCommand)
    }

    private suspend fun runConnectAndLoadGallery(connectCommand: CameraRuntimeCommand) {
        val connectResult = client.send(
            connectCommand,
            idempotencyKey = "connect:${UUID.randomUUID()}",
            payloadFingerprint = connectCommand.toString(),
        )
        if (connectResult !is CameraRuntimeCommandResult.Completed) {
            return
        }
        refreshPairedCameras()
        val galleryResult = client.send(
            CameraRuntimeCommand.LoadGallery("all-media"),
            idempotencyKey = "gallery:${connectResult.resultReference}",
            payloadFingerprint = "all-media",
        )
        if (galleryResult !is CameraRuntimeCommandResult.Completed) {
            return
        }
    }

    private fun refreshPairedCameras() {
        _pairedCameras.value = pairingStore.loadAll()
        _selectedCameraId.value = pairingStore.load()?.cameraId
    }

    private fun applyDownloadState(download: CameraDownloadState) {
        val batchID = when (download) {
            CameraDownloadState.Idle -> null
            is CameraDownloadState.Queued -> download.batchID
            is CameraDownloadState.Active -> download.batchID
            is CameraDownloadState.Stopping -> download.batchID
            is CameraDownloadState.Paused -> download.batchID
            is CameraDownloadState.Recovering -> download.batchID
            is CameraDownloadState.Completed -> download.batchID
            is CameraDownloadState.Cancelled -> download.batchID
            is CameraDownloadState.Failed -> download.batchID
        }
        val handles = batchID?.let(transferHandlesByBatch::get).orEmpty()
        when (download) {
            is CameraDownloadState.Queued,
            is CameraDownloadState.Active,
            is CameraDownloadState.Stopping,
            is CameraDownloadState.Recovering,
            -> _isTransferring.value = true
            is CameraDownloadState.Completed -> {
                _items.value = _items.value.map {
                    if (it.file.info.handle in handles) it.copy(state = TransferState.DONE, progress = 1f) else it
                }
                val completed = _items.value.filter { it.file.info.handle in handles }
                _downloadedItems.value = (_downloadedItems.value + completed).distinctBy { it.file.info.handle }
                _historyItems.value = (_historyItems.value + completed).distinctBy { it.file.info.handle }
                transferHandlesByBatch.remove(download.batchID)
                _isTransferring.value = false
            }
            is CameraDownloadState.Paused -> {
                _items.value = TransferPausePolicy.markActiveAndPendingPaused(_items.value)
                _isTransferring.value = false
            }
            is CameraDownloadState.Cancelled,
            is CameraDownloadState.Failed,
            -> {
                _items.value = _items.value.map {
                    if (it.file.info.handle in handles) it.copy(state = TransferState.ERROR, progress = 0f) else it
                }
                batchID?.let(transferHandlesByBatch::remove)
                _isTransferring.value = false
            }
            CameraDownloadState.Idle -> _isTransferring.value = false
        }
    }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }
}
