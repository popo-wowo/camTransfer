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
import com.camtransfer.runtime.service.CameraRuntimeClient
import com.camtransfer.service.CameraConnectionIssue
import com.camtransfer.service.CameraConnectionStep
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.service.CameraVendorPairedCameraStore
import com.camtransfer.service.TransferPausePolicy
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

class CameraRuntimeViewModel(app: Application) : AndroidViewModel(app) {
    private val client = CameraRuntimeClient(app)
    private val pairingStore = CameraVendorPairedCameraStore(app)
    private val transferPrefs = app.getSharedPreferences("camtransfer.transfer", 0)

    val snapshot = client.snapshot
    val gallerySession = client.gallerySession

    private val _state = MutableStateFlow(ConnectionState.IDLE)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()
    private val _statusText = MutableStateFlow("")
    val statusText: StateFlow<String> = _statusText.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _connectionIssue = MutableStateFlow<CameraConnectionIssue?>(null)
    val connectionIssue: StateFlow<CameraConnectionIssue?> = _connectionIssue.asStateFlow()
    private val _activeStep = MutableStateFlow<CameraConnectionStep?>(null)
    val activeStep: StateFlow<CameraConnectionStep?> = _activeStep.asStateFlow()
    private val _pairedCameras = MutableStateFlow<List<CameraVendorPairedCameraRecord>>(emptyList())
    val pairedCameras: StateFlow<List<CameraVendorPairedCameraRecord>> = _pairedCameras.asStateFlow()
    private val _selectedCameraId = MutableStateFlow<String?>(null)
    val selectedCameraId: StateFlow<String?> = _selectedCameraId.asStateFlow()
    private val _galleryConnectionEvent = MutableStateFlow(0L)
    val galleryConnectionEvent: StateFlow<Long> = _galleryConnectionEvent.asStateFlow()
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
                _state.value = when (current.session) {
                    CameraSessionState.Idle -> if (_pairedCameras.value.isEmpty()) ConnectionState.IDLE else ConnectionState.PAIRED
                    is CameraSessionState.Connecting -> ConnectionState.CONNECTING_WIFI
                    is CameraSessionState.TransportReady -> ConnectionState.CONNECTED
                    is CameraSessionState.Disconnecting -> ConnectionState.CONNECTING_PTP
                    is CameraSessionState.Failed -> ConnectionState.ERROR
                }
                _statusText.value = when (current.session) {
                    CameraSessionState.Idle -> if (_pairedCameras.value.isEmpty()) "尚未配对相机" else "相机已配对"
                    is CameraSessionState.Connecting -> "正在建立相机会话"
                    is CameraSessionState.TransportReady -> if (current.galleryReady) "相机相册已就绪" else "正在读取相机相册"
                    is CameraSessionState.Disconnecting -> "正在安全断开相机"
                    is CameraSessionState.Failed -> "相机会话失败"
                }
                if (current.galleryReady) _galleryConnectionEvent.value += 1
                applyDownloadState(current.download)
            }
        }
    }

    fun connect() {
        viewModelScope.launch {
            runCommandFlow(pairWhenMissing = _pairedCameras.value.isEmpty())
        }
    }

    fun enterCameraAlbum() {
        viewModelScope.launch { runCommandFlow(pairWhenMissing = false) }
    }

    fun confirmCameraPairingSucceeded() = connect()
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
        _error.value = null
        val connectCommand = if (pairWhenMissing) {
            CameraRuntimeCommand.PairAndConnect
        } else {
            val cameraID = _selectedCameraId.value ?: pairingStore.load()?.cameraId
            if (cameraID == null) CameraRuntimeCommand.PairAndConnect else CameraRuntimeCommand.Connect(cameraID)
        }
        val connectResult = client.send(
            connectCommand,
            idempotencyKey = "connect:${UUID.randomUUID()}",
            payloadFingerprint = connectCommand.toString(),
        )
        if (connectResult !is CameraRuntimeCommandResult.Completed) {
            _error.value = (connectResult as? CameraRuntimeCommandResult.Failed)?.error?.message ?: "连接失败"
            return
        }
        refreshPairedCameras()
        val galleryResult = client.send(
            CameraRuntimeCommand.LoadGallery("all-media"),
            idempotencyKey = "gallery:${connectResult.resultReference}",
            payloadFingerprint = "all-media",
        )
        if (galleryResult !is CameraRuntimeCommandResult.Completed) {
            _error.value = (galleryResult as? CameraRuntimeCommandResult.Failed)?.error?.message ?: "读取相册失败"
        }
    }

    private fun refreshPairedCameras() {
        _pairedCameras.value = pairingStore.loadAll()
        _selectedCameraId.value = pairingStore.load()?.cameraId
        if (_pairedCameras.value.isNotEmpty() && _state.value == ConnectionState.IDLE) {
            _state.value = ConnectionState.PAIRED
        }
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
