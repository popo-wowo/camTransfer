package com.camtransfer.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.download.CameraDownloadProgress
import com.camtransfer.runtime.CameraDownloadState
import com.camtransfer.runtime.CameraExecutionState
import com.camtransfer.runtime.CameraRecoveryState
import com.camtransfer.runtime.pendingRecoveryBatch
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraRuntimeMediaKey
import com.camtransfer.runtime.CameraPairingState
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import com.camtransfer.runtime.service.CameraRuntimeClient
import com.camtransfer.quickdownload.QuickDownloadEntryIntent
import com.camtransfer.quickdownload.QuickDownloadEntryPolicy
import com.camtransfer.quickdownload.QuickDownloadRule
import com.camtransfer.quickdownload.QuickDownloadRuleState
import com.camtransfer.quickdownload.QuickDownloadRuleStore
import com.camtransfer.quickdownload.QuickDownloadStartRequest
import com.camtransfer.quickdownload.QuickDownloadSubmissionAdapter
import com.camtransfer.service.CameraConnectionIssue
import com.camtransfer.service.CameraForgetPairingResult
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
import kotlinx.coroutines.CompletableDeferred

enum class ConnectionState {
    IDLE,
    SCANNING,
    CONNECTING_BLE,
    WAITING_CAMERA_CONFIRMATION,
    PAIRED,
    CONNECTING_WIFI,
    CONNECTING_PTP,
    TRANSPORT_READY,
    CATALOG_LOADING,
    CONNECTED,
    ERROR,
}

internal class CameraConnectionIntentAdmission(
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private var activeToken: String? = null
    val isActive: Boolean
        get() = activeToken != null

    @Synchronized
    fun begin(): String? {
        if (activeToken != null) return null
        return tokenFactory().also { activeToken = it }
    }

    @Synchronized
    fun finish(token: String): Boolean {
        if (activeToken != token) return false
        activeToken = null
        return true
    }
}

internal class CameraDisconnectIntentKeys(
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private var activeToken: String? = null
    private val consumedPrefixes = mutableSetOf<String>()

    @Synchronized
    fun take(prefix: String): String? {
        if (prefix in consumedPrefixes) return null
        val token = activeToken ?: tokenFactory().also { activeToken = it }
        consumedPrefixes += prefix
        return "$prefix:$token"
    }

    @Synchronized
    fun beginNewConnectionAttempt() {
        activeToken = null
        consumedPrefixes.clear()
    }
}

internal enum class CameraGalleryEntryAction {
    NONE,
    PAIR,
    LOAD_GALLERY,
    CONNECT_AND_LOAD,
}

internal object CameraGalleryEntryPolicy {
    fun action(snapshot: CameraRuntimeSnapshot, cameraID: String?): CameraGalleryEntryAction {
        if (cameraID == null) return CameraGalleryEntryAction.PAIR
        val prepared = when (val phase = snapshot.execution) {
            is CameraExecutionState.SessionPrepared -> phase.session
            is CameraExecutionState.CatalogLoading -> phase.session
            is CameraExecutionState.GalleryReady -> phase.session
            is CameraExecutionState.QuickQuerying -> phase.session
            else -> null
        }
        if (prepared?.cameraID == cameraID) {
            return if (snapshot.galleryReady) CameraGalleryEntryAction.NONE else CameraGalleryEntryAction.LOAD_GALLERY
        }
        if (snapshot.execution is CameraExecutionState.Connecting ||
            snapshot.execution is CameraExecutionState.Terminating ||
            snapshot.execution is CameraExecutionState.DownloadAdmitting ||
            snapshot.execution is CameraExecutionState.Downloading ||
            snapshot.execution is CameraExecutionState.Recovering
        ) return CameraGalleryEntryAction.NONE
        return CameraGalleryEntryAction.CONNECT_AND_LOAD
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
    companion object {
        fun from(
            snapshot: CameraRuntimeSnapshot,
            hasRememberedPairing: Boolean,
        ): CameraRuntimeConnectionPresentation {
            val execution = snapshot.connection
            val failure = execution?.firstFailure
            val issue = when (snapshot.pairing) {
                CameraPairingState.SCANNING -> null
                else -> failure?.toConnectionIssue() ?: snapshot.startupIssue
            }
            val state = when {
                snapshot.pairing == CameraPairingState.SCANNING -> ConnectionState.SCANNING
                snapshot.pairing == CameraPairingState.AWAITING_CONFIRMATION -> ConnectionState.WAITING_CAMERA_CONFIRMATION
                else -> when (snapshot.execution) {
                    is CameraExecutionState.Failed -> ConnectionState.ERROR
                    is CameraExecutionState.GalleryReady,
                    is CameraExecutionState.DownloadAdmitting,
                    is CameraExecutionState.Downloading,
                    -> ConnectionState.CONNECTED
                    is CameraExecutionState.CatalogLoading,
                    is CameraExecutionState.QuickQuerying,
                    -> ConnectionState.CATALOG_LOADING
                    is CameraExecutionState.SessionPrepared -> ConnectionState.TRANSPORT_READY
                    is CameraExecutionState.Terminating,
                    is CameraExecutionState.Recovering,
                    -> ConnectionState.CONNECTING_PTP
                    is CameraExecutionState.Connecting -> stateForBarrier(execution?.currentBarrier)
                    CameraExecutionState.Idle -> if (hasRememberedPairing) ConnectionState.PAIRED else ConnectionState.IDLE
                }
            }
            val status = when {
                snapshot.pairing == CameraPairingState.SCANNING -> "正在发现相机"
                snapshot.pairing == CameraPairingState.AWAITING_CONFIRMATION -> "等待相机完成配对确认"
                else -> when (snapshot.execution) {
                    is CameraExecutionState.Failed -> failure?.let { "连接失败：${it.barrier.name}" }
                        ?: snapshot.execution.failure.message
                    is CameraExecutionState.GalleryReady -> "相机相册已就绪"
                    is CameraExecutionState.DownloadAdmitting,
                    is CameraExecutionState.Downloading,
                    -> "正在从相机下载文件"
                    is CameraExecutionState.CatalogLoading,
                    is CameraExecutionState.QuickQuerying,
                    -> "正在读取相机相册"
                    is CameraExecutionState.SessionPrepared -> "相机会话已建立，等待读取相册"
                    is CameraExecutionState.Terminating -> "正在安全断开相机"
                    is CameraExecutionState.Recovering -> "正在恢复相机传输"
                    is CameraExecutionState.Connecting -> statusForBarrier(
                        execution?.currentBarrier,
                        hasRememberedPairing,
                    )
                    CameraExecutionState.Idle -> if (hasRememberedPairing) "相机已配对" else "尚未配对相机"
                }
            }
            return CameraRuntimeConnectionPresentation(
                state = state,
                statusText = status,
                error = failure?.detail.takeUnless { snapshot.pairing == CameraPairingState.SCANNING },
                currentBarrier = execution?.currentBarrier,
                planRevision = execution?.planRevision,
                firstFailure = failure,
                connectionIssue = issue,
                galleryReady = snapshot.galleryReady,
            )
        }

        private fun stateForBarrier(barrier: CameraConnectionBarrier?): ConnectionState = when (barrier) {
            CameraConnectionBarrier.DISCOVERING -> ConnectionState.CONNECTING_BLE
            CameraConnectionBarrier.IDENTITY_RESOLVED -> ConnectionState.CONNECTING_BLE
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

        private fun statusForBarrier(
            barrier: CameraConnectionBarrier?,
            hasRememberedPairing: Boolean,
        ): String = when (barrier) {
            CameraConnectionBarrier.DISCOVERING -> if (hasRememberedPairing) {
                "正在直连已配对相机"
            } else {
                "正在发现相机"
            }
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
            CameraConnectionFailureKind.BLE_CONNECTION_FAILED -> retryBleConnectionIssue()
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
            CameraConnectionFailureKind.TRANSPORT_LOST -> CameraConnectionIssue(
                phase = barrier.toConnectionStep().phase,
                step = barrier.toConnectionStep(),
                failure = com.camtransfer.service.CameraConnectionFailure.PtpNotReady,
                title = "相机连接已断开",
                detail = "相机 Wi-Fi 或 PTP 会话已断开。配对记录仍然保留，可以直接重新连接。",
                primaryAction = CameraConnectionAction.RetryConnection,
                secondaryAction = CameraConnectionAction.ExportDiagnosticLog,
            )
            CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
            CameraConnectionFailureKind.STALE_GENERATION,
            -> CameraConnectionIssue(
                phase = barrier.toConnectionStep().phase,
                step = barrier.toConnectionStep(),
                failure = com.camtransfer.service.CameraConnectionFailure.Unknown,
                title = "上次连接已结束，请重新连接",
                detail = detail,
                primaryAction = CameraConnectionAction.RetryConnection,
            )
            CameraConnectionFailureKind.CANCELLED -> CameraConnectionIssue.unknown(barrier.toConnectionStep(), detail)
            CameraConnectionFailureKind.TIMEOUT -> when (barrier) {
                CameraConnectionBarrier.DISCOVERING,
                CameraConnectionBarrier.IDENTITY_RESOLVED,
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                -> retryBleConnectionIssue()
                CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY,
                CameraConnectionBarrier.WIFI_BOUND,
                -> CameraConnectionIssue.wifiJoinTimeout()
                else -> CameraConnectionIssue.ptpNotReady()
            }
            else -> CameraConnectionIssue.unknown(barrier.toConnectionStep(), detail)
        }

        private fun CameraConnectionFailure.retryBleConnectionIssue() = CameraConnectionIssue(
            phase = barrier.toConnectionStep().phase,
            step = barrier.toConnectionStep(),
            failure = com.camtransfer.service.CameraConnectionFailure.Unknown,
            title = "蓝牙连接未能建立",
            detail = "配对记录仍然保留。请确认相机已开启且未被其他设备占用，然后重试连接。",
            primaryAction = CameraConnectionAction.RetryConnection,
            secondaryAction = CameraConnectionAction.ExportDiagnosticLog,
        )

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
    private val quickDownloadRuleStore = QuickDownloadRuleStore(app)
    private val connectionIntentAdmission = CameraConnectionIntentAdmission()
    private val disconnectIntentKeys = CameraDisconnectIntentKeys()
    private val quickDownloadSubmissionAdapter = QuickDownloadSubmissionAdapter { request ->
        val batchID = UUID.randomUUID()
        client.send(
            CameraRuntimeCommand.StartQuickDownload(
                batchID = batchID,
                cameraID = request.cameraID,
                rule = request.rule.filter,
                mode = request.rule.transferMode,
                completionPolicy = request.rule.completionPolicy,
            ),
            idempotencyKey = "quick-download:$batchID",
            payloadFingerprint = "${request.cameraID}:${request.rule}",
        )
    }

    val accessIssue = client.accessIssue
    fun dismissAccessIssue() = client.dismissAccessIssue()

    val snapshot = client.snapshot
    val galleryPresentation = client.galleryPresentation
    val galleryIntents = client.galleryIntents
    val navigationEffect = client.navigationEffect
    private val _quickDownloadRuleState = MutableStateFlow(quickDownloadRuleStore.load())
    val quickDownloadRuleState: StateFlow<QuickDownloadRuleState> = _quickDownloadRuleState.asStateFlow()

    private val _pairedCameras = MutableStateFlow<List<CameraVendorPairedCameraRecord>>(emptyList())
    val pairedCameras: StateFlow<List<CameraVendorPairedCameraRecord>> = _pairedCameras.asStateFlow()
    private val _selectedCameraId = MutableStateFlow<String?>(null)
    private val _forgetPairingResult = MutableStateFlow<CameraForgetPairingResult?>(null)
    val forgetPairingResult = _forgetPairingResult.asStateFlow()
    val selectedCameraId: StateFlow<String?> = _selectedCameraId.asStateFlow()
    val connectionPresentation = combine(snapshot, _pairedCameras) { current, cameras ->
        CameraRuntimeConnectionPresentation.from(current, cameras.isNotEmpty())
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
    private val transferKeysByBatch = mutableMapOf<UUID, Set<String>>()
    private var pendingDownloadAdmission: CompletableDeferred<Boolean>? = null

    init {
        refreshPairedCameras()
        viewModelScope.launch {
            client.bind()
            client.snapshot.collect { current ->
                applyDownloadState(current.download)
            }
        }
        viewModelScope.launch {
            combine(client.downloadProgress, client.snapshot) { progress, state -> progress to state }
                .collect { (progress, state) ->
                    if (progress != null) applyDownloadProgress(progress, state)
                }
        }
    }

    fun connect() {
        submitConnect(pairWhenMissing = _pairedCameras.value.isEmpty())
    }

    private fun submitConnect(pairWhenMissing: Boolean) {
        val attemptToken = connectionIntentAdmission.begin() ?: return
        disconnectIntentKeys.beginNewConnectionAttempt()
        viewModelScope.launch {
            try {
                runCommandFlow(pairWhenMissing = pairWhenMissing, attemptToken = attemptToken)
            } finally {
                connectionIntentAdmission.finish(attemptToken)
            }
        }
    }

    fun enterCameraAlbum() {
        submitConnect(pairWhenMissing = false)
    }

    fun quickDownloadEntry(clickedCameraID: String): QuickDownloadEntryIntent =
        QuickDownloadEntryPolicy.action(
            configured = quickDownloadRuleStore.load().configured,
            clickedCameraID = CameraConnectionEntryPolicy.quickDownloadCameraID(
                clickedCameraID = clickedCameraID,
                selectedCameraID = _selectedCameraId.value,
            ),
        )

    fun startSavedQuickDownload(intent: QuickDownloadEntryIntent.StartSaved) {
        val saved = quickDownloadRuleStore.load()
        if (!saved.configured) return
        startQuickDownload(intent.cameraID, saved.rule)
    }

    fun saveQuickDownload(
        intent: QuickDownloadEntryIntent,
        rule: QuickDownloadRule,
    ): Boolean {
        if (!quickDownloadRuleStore.save(rule)) return false
        _quickDownloadRuleState.value = quickDownloadRuleStore.load()
        if (intent is QuickDownloadEntryIntent.ConfigureAndStart) {
            startQuickDownload(intent.cameraID, rule)
        }
        return true
    }

    fun acknowledgeNavigationEffect(effectID: Long) {
        viewModelScope.launch { client.acknowledgeNavigationEffect(effectID) }
    }

    fun setAppForeground(isForeground: Boolean) {
        viewModelScope.launch { client.setAppForeground(isForeground) }
    }

    private val recoveryAction = CameraConnectionIntentAdmission()
    private val _recoveryError = MutableStateFlow<UUID?>(null)
    val recoveryError = _recoveryError.asStateFlow()

    fun resolveInterruptedDownload(batchID: UUID, discard: Boolean) {
        val current = snapshot.value
        if (current.pendingRecoveryBatch() != batchID) return
        val token = recoveryAction.begin() ?: return
        _recoveryError.value = null
        viewModelScope.launch {
            try {
                val required = current.recovery as? CameraRecoveryState.CameraTransferRequired
                val command = when {
                    discard -> CameraRuntimeCommand.DiscardRecovery(batchID)
                    required == null -> {
                        client.bindForForegroundLocalRecovery()
                        return@launch
                    }
                    required.canIdentifyMedia -> CameraRuntimeCommand.ConfirmRecovery(batchID)
                    else -> return@launch
                }
                val key = "${command.type.name}:$batchID"
                val result = client.send(command, "$key:$token", key)
                if (result !is CameraRuntimeCommandResult.Completed) _recoveryError.value = batchID
            } finally {
                recoveryAction.finish(token)
            }
        }
    }

    private fun startQuickDownload(cameraID: String, rule: QuickDownloadRule) {
        viewModelScope.launch {
            quickDownloadSubmissionAdapter.submit(QuickDownloadStartRequest(cameraID, rule))
        }
    }

    fun confirmCameraPairingSucceeded() {
        val attemptToken = connectionIntentAdmission.begin() ?: return
        disconnectIntentKeys.beginNewConnectionAttempt()
        viewModelScope.launch {
            try {
                val result = client.send(
                    CameraRuntimeCommand.ConfirmPairingAndConnect,
                    idempotencyKey = "confirm-pairing:$attemptToken",
                    payloadFingerprint = CameraRuntimeCommand.ConfirmPairingAndConnect.toString(),
                )
                if (result is CameraRuntimeCommandResult.Completed) refreshPairedCameras()
            } finally {
                connectionIntentAdmission.finish(attemptToken)
            }
        }
    }

    fun retryConnection() = enterCameraAlbum()
    fun retryCurrentIssue() = enterCameraAlbum()

    fun disconnect() {
        viewModelScope.launch {
            client.send(
                CameraRuntimeCommand.Disconnect("user-disconnect"),
                idempotencyKey = disconnectIntentKeys.take("disconnect-user") ?: return@launch,
                payloadFingerprint = "user-disconnect",
            )
        }
    }

    fun prepareForgetPairing(cameraID: String): CameraRuntimeCommand.ForgetPairing? =
        pairingStore.selectionRevision(cameraID)?.let { CameraRuntimeCommand.ForgetPairing(cameraID, it) }

    fun forgetPairing(command: CameraRuntimeCommand.ForgetPairing) {
        viewModelScope.launch {
            val result = client.send(
                command,
                idempotencyKey = "${command.fingerprint}:${command.confirmationID}",
                payloadFingerprint = command.fingerprint,
            )
            val reference = when (result) {
                is CameraRuntimeCommandResult.Completed -> result.resultReference
                is CameraRuntimeCommandResult.Replayed -> result.resultReference
                else -> null
            }
            refreshPairedCameras()
            _forgetPairingResult.value = CameraForgetPairingResult.entries.firstOrNull { it.name == reference }
                ?: CameraForgetPairingResult.UNCONFIRMED
        }
    }

    fun dismissForgetPairingResult() {
        _forgetPairingResult.value = null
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
        val session = (snapshot.value.session as? com.camtransfer.runtime.CameraSessionState.TransportReady)?.identity ?: return
        val existing = _items.value.associateBy { it.presentationKey }.toMutableMap()
        files.forEach {
            val item = TransferItem(it, downloadMode = downloadMode, sourceSession = session)
            existing[item.presentationKey] = item
        }
        _items.value = existing.values.toList()
    }

    fun removePending(files: List<CameraFile>) {
        val handles = files.mapTo(mutableSetOf()) { it.info.handle }
        val session = (snapshot.value.session as? com.camtransfer.runtime.CameraSessionState.TransportReady)?.identity
        _items.value = _items.value.filterNot {
            it.sourceSession == session && it.file.info.handle in handles && it.state == TransferState.PENDING
        }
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
        val session = (snapshot.value.session as? com.camtransfer.runtime.CameraSessionState.TransportReady)?.identity ?: return
        val queued = _items.value.filter { it.state == TransferState.PENDING && it.sourceSession == session }
        if (queued.isEmpty()) return
        val gallery = galleryPresentation.value.catalog ?: return
        val mediaByHandle = gallery.media.associateBy { it.locator.objectHandle.toInt() }
        val selectedMedia = queued.mapNotNull { mediaByHandle[it.file.info.handle] }
        if (selectedMedia.size != queued.size) return
        val batchID = UUID.randomUUID()
        val selectedKeys = queued.mapTo(mutableSetOf()) { it.presentationKey }
        transferKeysByBatch[batchID] = selectedKeys
        val admission = CompletableDeferred<Boolean>()
        pendingDownloadAdmission = admission
        _isTransferring.value = true
        _items.value = _items.value.map {
            if (it.presentationKey in selectedKeys) {
                it.copy(state = TransferState.PENDING, downloadMode = downloadMode)
            } else it
        }
        viewModelScope.launch {
            try {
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
                admission.complete(result is CameraRuntimeCommandResult.Completed)
                if (result !is CameraRuntimeCommandResult.Completed) {
                    _items.value = _items.value.map {
                        if (it.presentationKey in selectedKeys && it.state != TransferState.DONE) {
                            it.copy(state = TransferState.ERROR, progress = 0f)
                        } else it
                    }
                    _isTransferring.value = false
                }
            } catch (error: Exception) {
                admission.complete(false)
                _items.value = _items.value.map {
                    if (it.presentationKey in selectedKeys && it.state != TransferState.DONE) {
                        it.copy(state = TransferState.ERROR, error = "下载未能启动")
                    } else it
                }
                _isTransferring.value = false
                if (error is kotlinx.coroutines.CancellationException) throw error
            } finally {
                if (pendingDownloadAdmission === admission) pendingDownloadAdmission = null
                applyDownloadState(snapshot.value.download)
            }
        }
    }

    fun pauseTransfers(onPaused: (() -> Unit)? = null, onFailure: (() -> Unit)? = null) {
        viewModelScope.launch {
            try {
                // Admission owns the media lane before the batch appears in the snapshot.
                pendingDownloadAdmission?.await()
                val batchID = when (val download = snapshot.value.download) {
                    is CameraDownloadState.Active -> download.batchID
                    is CameraDownloadState.Queued -> download.batchID
                    is CameraDownloadState.Stopping -> download.batchID
                    is CameraDownloadState.Recovering -> download.batchID
                    else -> null
                }
                if (batchID == null) {
                    if (snapshot.value.execution is CameraExecutionState.DownloadAdmitting) onFailure?.invoke()
                    else onPaused?.invoke()
                    return@launch
                }
                val result = client.send(
                    CameraRuntimeCommand.PauseDownload(batchID),
                    idempotencyKey = "pause:$batchID:${UUID.randomUUID()}",
                    payloadFingerprint = batchID.toString(),
                )
                val current = snapshot.value
                val stopped = !current.download.ownsExclusiveMediaLane &&
                    current.execution !is CameraExecutionState.DownloadAdmitting &&
                    current.execution !is CameraExecutionState.Downloading
                if (result is CameraRuntimeCommandResult.Completed || stopped) onPaused?.invoke() else onFailure?.invoke()
            } catch (error: Exception) {
                onFailure?.invoke()
                if (error is kotlinx.coroutines.CancellationException) throw error
            }
        }
    }

    fun syncDownloadedFiles(files: List<CameraFile>) = Unit
    fun clearDownloadedCache() {
        _downloadedItems.value = emptyList()
        _historyItems.value = emptyList()
        _items.value = _items.value.filterNot { it.state == TransferState.DONE }
    }

    private suspend fun runCommandFlow(pairWhenMissing: Boolean, attemptToken: String) {
        val cameraID = if (pairWhenMissing) null else _selectedCameraId.value ?: pairingStore.load()?.cameraId
        when (CameraGalleryEntryPolicy.action(snapshot.value, cameraID)) {
            CameraGalleryEntryAction.NONE -> Unit
            CameraGalleryEntryAction.PAIR -> runConnectAndLoadGallery(CameraRuntimeCommand.PairAndConnect, attemptToken)
            CameraGalleryEntryAction.LOAD_GALLERY -> loadGallery(attemptToken)
            CameraGalleryEntryAction.CONNECT_AND_LOAD -> {
                runConnectAndLoadGallery(CameraRuntimeCommand.Connect(requireNotNull(cameraID)), attemptToken)
            }
        }
    }

    private suspend fun runConnectAndLoadGallery(connectCommand: CameraRuntimeCommand, attemptToken: String) {
        val connectResult = client.send(
            connectCommand,
            idempotencyKey = "connect:$attemptToken:${connectCommand.type.name}",
            payloadFingerprint = connectCommand.toString(),
        )
        if (connectResult !is CameraRuntimeCommandResult.Completed) {
            return
        }
        refreshPairedCameras()
        loadGallery(connectResult.resultReference ?: attemptToken)
    }

    private suspend fun loadGallery(attemptReference: String) {
        val galleryResult = client.send(
            CameraRuntimeCommand.LoadGallery("all-media"),
            idempotencyKey = "gallery:$attemptReference",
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
        val keys = batchID?.let(transferKeysByBatch::get).orEmpty()
        when (download) {
            is CameraDownloadState.Queued,
            is CameraDownloadState.Active,
            is CameraDownloadState.Stopping,
            is CameraDownloadState.Recovering,
            -> _isTransferring.value = true
            is CameraDownloadState.Completed -> {
                transferKeysByBatch.remove(download.batchID)
                _isTransferring.value = false
            }
            is CameraDownloadState.Paused -> {
                _items.value = TransferPausePolicy.markActiveAndPendingPaused(_items.value)
                transferKeysByBatch.remove(download.batchID)
                _isTransferring.value = false
            }
            is CameraDownloadState.Cancelled,
            is CameraDownloadState.Failed,
            -> {
                _items.value = _items.value.map {
                    if (it.presentationKey in keys && it.state != TransferState.DONE) it.copy(state = TransferState.ERROR, progress = 0f) else it
                }
                batchID?.let(transferKeysByBatch::remove)
                _isTransferring.value = false
            }
            CameraDownloadState.Idle -> _isTransferring.value = pendingDownloadAdmission?.isCompleted == false ||
                snapshot.value.execution is CameraExecutionState.DownloadAdmitting
        }
        if (pendingDownloadAdmission?.isCompleted == false || snapshot.value.execution is CameraExecutionState.DownloadAdmitting) {
            _isTransferring.value = true
        }
    }

    private fun applyDownloadProgress(progress: CameraDownloadProgress, state: CameraRuntimeSnapshot) {
        val session = (state.session as? com.camtransfer.runtime.CameraSessionState.TransportReady)?.identity
        _items.value = CameraDownloadPresentationPolicy.project(_items.value, progress, session)
        val completed = _items.value.filter { it.state == TransferState.DONE }
        _downloadedItems.value = (_downloadedItems.value + completed).distinctBy { it.presentationKey }
        _historyItems.value = (_historyItems.value + completed).distinctBy { it.presentationKey }
    }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }
}
