package com.camtransfer.runtime.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.camtransfer.AppPermissionPolicy
import com.camtransfer.R
import com.camtransfer.service.DiagnosticLog
import com.camtransfer.download.MediaStoreDownloadSink
import com.camtransfer.download.ConfiguredDownloadSinkFactory
import com.camtransfer.download.CameraDownloadRuntime
import com.camtransfer.service.DownloadFolderSettingsStore
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.CameraSessionRuntime
import com.camtransfer.runtime.DefaultCameraSessionRuntime
import com.camtransfer.runtime.SessionMutationCoordinator
import com.camtransfer.media.wifi.VendorWifiCameraSessionFactory
import com.camtransfer.service.CameraService
import com.camtransfer.service.DiagnosticCameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class CameraRuntimeService : LifecycleService() {
    inner class RuntimeBinder : Binder() {
        val runtime: CameraSessionRuntime get() = this@CameraRuntimeService.runtime
        val isForeground: Boolean get() = foreground
        fun beginCameraCommand() { pendingCameraCommands++ }

        fun finishCameraCommand() {
            pendingCameraCommands = (pendingCameraCommands - 1).coerceAtLeast(0)
            applySnapshot(runtime.snapshot.value)
        }
    }

    private val binder = RuntimeBinder()
    private lateinit var database: CamTransferDatabase
    private lateinit var runtime: CameraSessionRuntime
    private lateinit var telemetry: CameraRuntimeTelemetrySink
    private var boundClients = 0
    private var foreground = false
    private var pendingCameraCommands = 0
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeRenewal: Job? = null
    private var destroying = false
    private var ownsRuntime = false
    private val runtimeJob = SupervisorJob()

    override fun onCreate() {
        super.onCreate()
        ownsRuntime = processOwner.tryAcquire()
        // Until the previous instance drains its socket and DB, null bindings are retryable.
        if (!ownsRuntime) return
        val telemetry = DiagnosticCameraRuntimeTelemetrySink(applicationContext)
        this.telemetry = telemetry
        val cameraService = CameraService(applicationContext)
        val sessionFactory = VendorWifiCameraSessionFactory.production(
            cameraService.productionConnectionPrimitives(),
            telemetry = telemetry,
            telemetryContextProvider = ::runtimeTelemetryContextFor,
        )
        database = CameraRuntimeDatabaseFactory.open(applicationContext, DATABASE_NAME)
        val journal = RoomRuntimeJournal(database)
        val folderSettingsStore = DownloadFolderSettingsStore(applicationContext)
        val sinkFactory = ConfiguredDownloadSinkFactory(applicationContext, folderSettingsStore, telemetry)
        val mediaStoreSink = sinkFactory.forNew()
        runtime = DefaultCameraSessionRuntime(
            scope = CoroutineScope(runtimeJob + Dispatchers.Default),
            journal = journal,
            mutation = SessionMutationCoordinator(sessionFactory),
            sink = mediaStoreSink,
            sinkFactory = sinkFactory,
            downloadRuntime = CameraDownloadRuntime(
                journal = journal,
                telemetry = telemetry,
                sinkFactory = sinkFactory,
            ),
            telemetry = telemetry,
            pairNewCamera = cameraService::pairNewCameraForRuntime,
            confirmPairing = cameraService::confirmPairingForRuntime,
            cancelPairing = cameraService::cancelPairingForRuntime,
            connectionPreflight = { cameraID ->
                val issue = cameraService.registrationConsistencyIssue(cameraID)
                if (issue != null) throw com.camtransfer.service.CameraPairingIssueException(issue)
            },
            forgetPairingAction = cameraService::forgetPairing,
        )
        cameraService.setTransportBindingListener(runtime::bindWifiTransport)
        cameraService.setTransportLossListener(runtime::notifyTransportLost)
        telemetry.emitSafely(
            CameraRuntimeLogEvent.service(
                CameraRuntimeEvent.SERVICE_CREATED,
                CameraRuntimeTelemetryContext.noSession(CameraRuntimeExecutionState.IDLE),
                CameraRuntimeOutcome.SUCCESS,
            ),
        )
        lifecycleScope.launch {
            runtime.snapshot.collectLatest(::applySnapshot)
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        if (!ownsRuntime || destroying) return null
        boundClients += 1
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (!ownsRuntime || destroying) return false
        boundClients = (boundClients - 1).coerceAtLeast(0)
        if (boundClients == 0) pendingCameraCommands = 0
        applySnapshot(runtime.snapshot.value)
        return true
    }

    override fun onRebind(intent: Intent?) {
        boundClients += 1
        super.onRebind(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!ownsRuntime || destroying) {
            if (intent?.action == ACTION_ENSURE_CAMERA_FOREGROUND) {
                CameraRuntimeServiceController.acknowledge(intent, false)
            }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_ENSURE_CAMERA_FOREGROUND -> {
                val promoted = AppPermissionPolicy.hasCameraAccess(this) &&
                    (foreground || promoteCameraSession())
                CameraRuntimeServiceController.acknowledge(intent, promoted)
                if (!promoted && !foreground) stopSelfResult(startId)
                // A cancelled or timed-out caller must not leave a delayed start running.
                if (pendingCameraCommands == 0) applySnapshot(runtime.snapshot.value)
            }
            ACTION_DISCONNECT -> lifecycleScope.launch {
                CameraRuntimeServiceDisconnect.execute(
                    runtime = runtime,
                    source = "notification",
                    reason = "notification-action",
                )
            }
            ACTION_STOP_IF_IDLE -> applySnapshot(runtime.snapshot.value)
            null -> CameraRuntimeServicePolicy.nullIntentAction()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroying = true
        foreground = false
        try {
            releaseLocks()
            if (ownsRuntime) {
                ownsRuntime = false
                if (::runtime.isInitialized) runCatching { runtime.requestConnectionCancellation() }
                // Keep the mailbox live until the existing teardown has drained active transfers.
                processOwner.releaseAfter {
                    try {
                        if (::runtime.isInitialized) {
                            runtime.prepareForServiceDestruction("SERVICE_DESTROYED")
                            telemetry.emitSafely(
                                CameraRuntimeLogEvent.service(
                                    CameraRuntimeEvent.SERVICE_DESTROYED,
                                    runtimeTelemetryContext(),
                                    CameraRuntimeOutcome.SUCCESS,
                                ),
                            )
                        }
                    } finally {
                        try {
                            if (::runtime.isInitialized) runtime.close()
                        } finally {
                            runtimeJob.cancel()
                            runtimeJob.join()
                            if (::database.isInitialized) database.close()
                        }
                    }
                }
            }
        } finally {
            super.onDestroy()
        }
    }

    private fun runtimeTelemetryContext(): CameraRuntimeTelemetryContext {
        if (!::runtime.isInitialized) {
            return CameraRuntimeTelemetryContext.noSession(CameraRuntimeExecutionState.IDLE)
        }
        val snapshot = runtime.snapshot.value
        val identity = when (val session = snapshot.session) {
            is com.camtransfer.runtime.CameraSessionState.TransportReady -> session.identity
            is com.camtransfer.runtime.CameraSessionState.Disconnecting -> session.identity
            is com.camtransfer.runtime.CameraSessionState.Failed -> session.identity
            else -> null
        }
        return CameraRuntimeTelemetryContext(
            sessionID = com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID.of(
                identity?.sessionID?.toString()
                    ?: snapshot.connection?.connectionSessionID?.toString()
                    ?: "none",
            ),
            generation = identity?.generation ?: snapshot.connection?.generation ?: 0L,
            executionState = when (snapshot.execution) {
                com.camtransfer.runtime.CameraExecutionState.Idle -> CameraRuntimeExecutionState.IDLE
                is com.camtransfer.runtime.CameraExecutionState.Connecting -> CameraRuntimeExecutionState.CONNECTING
                is com.camtransfer.runtime.CameraExecutionState.SessionPrepared -> CameraRuntimeExecutionState.SESSION_PREPARED
                is com.camtransfer.runtime.CameraExecutionState.CatalogLoading -> CameraRuntimeExecutionState.CATALOG_LOADING
                is com.camtransfer.runtime.CameraExecutionState.GalleryReady -> CameraRuntimeExecutionState.GALLERY_READY
                is com.camtransfer.runtime.CameraExecutionState.QuickQuerying -> CameraRuntimeExecutionState.QUICK_QUERYING
                is com.camtransfer.runtime.CameraExecutionState.DownloadAdmitting -> CameraRuntimeExecutionState.DOWNLOAD_ADMITTING
                is com.camtransfer.runtime.CameraExecutionState.Downloading -> CameraRuntimeExecutionState.DOWNLOADING
                is com.camtransfer.runtime.CameraExecutionState.Recovering -> CameraRuntimeExecutionState.RECOVERING
                is com.camtransfer.runtime.CameraExecutionState.Terminating -> CameraRuntimeExecutionState.TERMINATING
                is com.camtransfer.runtime.CameraExecutionState.Failed -> CameraRuntimeExecutionState.FAILED
            },
        )
    }

    private fun runtimeTelemetryContextFor(
        identity: com.camtransfer.runtime.CameraSessionIdentity,
        fallbackExecutionState: CameraRuntimeExecutionState,
    ): CameraRuntimeTelemetryContext {
        if (::runtime.isInitialized) {
            val authoritative = runtimeTelemetryContext()
            if (authoritative.sessionID.value == identity.sessionID.toString() &&
                authoritative.generation == identity.generation
            ) {
                return authoritative
            }
        }
        return CameraRuntimeTelemetryContext(
            sessionID = com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
            generation = identity.generation,
            executionState = fallbackExecutionState,
        )
    }

    private fun applySnapshot(snapshot: com.camtransfer.runtime.CameraRuntimeSnapshot) {
        if (destroying) return
        val decision = CameraRuntimeServicePolicy.decide(snapshot, boundClients > 0)
        if (decision.foregroundRequired && foreground) {
            val text = CameraRuntimeNotificationPolicy.text(snapshot)
            if (text != notificationText) {
                try {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
                    notificationText = text
                } catch (_: SecurityException) {
                    // Notification visibility is optional. Keep the existing foreground service.
                }
            }
        } else if (foreground && pendingCameraCommands == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        if (foreground && (decision.holdWifiLock || decision.holdWakeLock)) acquireLocks() else releaseLocks()
        if (decision.stopSelf) stopSelf()
    }

    private var notificationText: String? = null

    private fun promoteCameraSession(): Boolean = try {
        ensureNotificationChannel()
        val text = "正在准备相机会话"
        startForeground(NOTIFICATION_ID, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        notificationText = text
        foreground = true
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    private fun notification(text: String): Notification {
        val disconnectIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, CameraRuntimeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_camtransfer)
            .setContentTitle("CamTransfer 相机会话")
            .setContentText(text)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "断开", disconnectIntent).build())
            .build()
    }

    private fun acquireLocks() {
        val acquired = CameraRuntimeServiceCleanup.acquireSessionLocks(
            acquireWifi = {
                if (wifiLock?.isHeld != true) {
                    wifiLock = getSystemService(WifiManager::class.java)
                        .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$TAG:wifi")
                    requireNotNull(wifiLock).apply { setReferenceCounted(false); acquire() }
                }
            },
            acquireWake = {
                if (wakeLock?.isHeld != true) {
                    wakeLock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:wake")
                    val lock = requireNotNull(wakeLock)
                    lock.setReferenceCounted(false)
                    lock.acquire(WAKE_TIMEOUT_MS)
                    wakeRenewal?.cancel()
                    wakeRenewal = lifecycleScope.launch {
                        // A non-reference-counted acquire replaces the previous timeout.
                        while (true) {
                            delay(WAKE_TIMEOUT_MS / 2)
                            if (wakeLock !== lock) break
                            val current = CameraRuntimeServicePolicy.decide(runtime.snapshot.value, boundClients > 0)
                            if (!foreground || !current.holdWakeLock || !AppPermissionPolicy.hasCameraAccess(this@CameraRuntimeService)) {
                                releaseLocks()
                                break
                            }
                            try {
                                lock.acquire(WAKE_TIMEOUT_MS)
                            } catch (_: RuntimeException) {
                                releaseLocks()
                                break
                            }
                        }
                    }
                }
            },
            releaseLocks = ::releaseLocks,
        )
        if (!acquired) DiagnosticLog.append(this, TAG, "Camera session locks unavailable")
    }

    private fun releaseLocks() {
        wakeRenewal?.cancel()
        wakeRenewal = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "相机会话", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    companion object {
        const val ACTION_ENSURE_CAMERA_FOREGROUND = "com.camtransfer.runtime.ENSURE_CAMERA_FOREGROUND"
        const val ACTION_DISCONNECT = "com.camtransfer.runtime.DISCONNECT"
        const val ACTION_STOP_IF_IDLE = "com.camtransfer.runtime.STOP_IF_IDLE"
        private val processOwner = CameraRuntimeServiceOwner()
        private const val TAG = "CameraRuntimeService"
        private const val WAKE_TIMEOUT_MS = 10 * 60 * 1_000L
        private const val DATABASE_NAME = "camtransfer-runtime.db"
        private const val CHANNEL_ID = "camera_runtime"
        private const val NOTIFICATION_ID = 4301
    }
}

internal object CameraRuntimeServiceCleanup {
    fun acquireSessionLocks(
        acquireWifi: () -> Unit,
        acquireWake: () -> Unit,
        releaseLocks: () -> Unit,
    ): Boolean = try {
        acquireWifi()
        acquireWake()
        true
    } catch (_: RuntimeException) {
        releaseLocks()
        false
    }
}

// One lease per process, including the interval after Android has destroyed the old Service.
internal class CameraRuntimeServiceOwner(
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val occupied = AtomicBoolean(false)

    fun tryAcquire(): Boolean = occupied.compareAndSet(false, true)

    fun releaseAfter(cleanup: suspend () -> Unit) {
        cleanupScope.launch {
            try {
                cleanup()
            } catch (error: Exception) {
                android.util.Log.e("CameraRuntimeService", "Camera runtime teardown failed", error)
            } finally {
                occupied.set(false)
            }
        }
    }
}
