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
import androidx.room.Room
import com.camtransfer.R
import com.camtransfer.download.MediaStoreDownloadSink
import com.camtransfer.persistence.CamTransferDatabase
import com.camtransfer.persistence.RoomRuntimeJournal
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraSessionRuntime
import com.camtransfer.runtime.DefaultCameraSessionRuntime
import com.camtransfer.runtime.SessionMutationCoordinator
import com.camtransfer.media.wifi.VendorWifiCameraSessionFactory
import com.camtransfer.service.CameraService
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CameraRuntimeService : LifecycleService() {
    inner class RuntimeBinder : Binder() {
        val runtime: CameraSessionRuntime get() = this@CameraRuntimeService.runtime
    }

    private val binder = RuntimeBinder()
    private lateinit var database: CamTransferDatabase
    private lateinit var runtime: CameraSessionRuntime
    private var boundClients = 0
    private var foreground = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val cameraService = CameraService(applicationContext)
        val sessionFactory = VendorWifiCameraSessionFactory.production(
            cameraService.productionConnectionPrimitives(),
        )
        database = Room.databaseBuilder(
            applicationContext,
            CamTransferDatabase::class.java,
            DATABASE_NAME,
        ).addMigrations(CamTransferDatabase.MIGRATION_1_2).build()
        runtime = DefaultCameraSessionRuntime(
            journal = RoomRuntimeJournal(database),
            mutation = SessionMutationCoordinator(sessionFactory),
            sink = MediaStoreDownloadSink(applicationContext),
            pairNewCamera = cameraService::pairNewCameraForRuntime,
            confirmPairing = cameraService::confirmPairingForRuntime,
        )
        lifecycleScope.launch {
            runtime.snapshot.collectLatest(::applySnapshot)
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        boundClients += 1
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundClients = (boundClients - 1).coerceAtLeast(0)
        applySnapshot(runtime.snapshot.value)
        return true
    }

    override fun onRebind(intent: Intent?) {
        boundClients += 1
        super.onRebind(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_ENSURE_STARTED -> showForegroundNotification("正在准备相机会话")
            ACTION_DISCONNECT -> lifecycleScope.launch {
                runtime.send(
                    CameraRuntimeCommandEnvelope(
                        commandID = UUID.randomUUID(),
                        idempotencyKey = "notification-disconnect",
                        payloadFingerprint = "notification-disconnect",
                        command = CameraRuntimeCommand.Disconnect("notification-action"),
                    ),
                )
            }
            ACTION_STOP_IF_IDLE -> applySnapshot(runtime.snapshot.value)
            null -> CameraRuntimeServicePolicy.nullIntentAction()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        if (::runtime.isInitialized) {
            runBlocking(Dispatchers.IO) {
                runCatching {
                    if (runtime.snapshot.value.session !is com.camtransfer.runtime.CameraSessionState.Idle) {
                        runtime.send(
                            CameraRuntimeCommandEnvelope(
                                commandID = UUID.randomUUID(),
                                idempotencyKey = "service-destroy-disconnect",
                                payloadFingerprint = "service-destroy",
                                command = CameraRuntimeCommand.Disconnect("service-destroy"),
                            ),
                        )
                    }
                }
            }
            runtime.close()
        }
        if (::database.isInitialized) database.close()
        super.onDestroy()
    }

    private fun applySnapshot(snapshot: com.camtransfer.runtime.CameraRuntimeSnapshot) {
        val decision = CameraRuntimeServicePolicy.decide(snapshot, boundClients > 0)
        if (decision.foregroundRequired) {
            showForegroundNotification(notificationText(snapshot))
        } else if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        if (decision.holdWifiLock || decision.holdWakeLock) acquireLocks() else releaseLocks()
        if (decision.stopSelf) stopSelf()
    }

    private fun showForegroundNotification(text: String) {
        ensureNotificationChannel()
        val disconnectIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, CameraRuntimeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_camtransfer)
            .setContentTitle("CamTransfer 相机会话")
            .setContentText(text)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "断开", disconnectIntent).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
    }

    private fun notificationText(snapshot: com.camtransfer.runtime.CameraRuntimeSnapshot): String = when {
        snapshot.download.ownsExclusiveMediaLane -> "正在从相机下载文件"
        snapshot.session is com.camtransfer.runtime.CameraSessionState.Connecting -> "正在连接相机"
        snapshot.session is com.camtransfer.runtime.CameraSessionState.Disconnecting -> "正在安全断开相机"
        else -> "相机已连接，后台保持媒体会话"
    }

    private fun acquireLocks() {
        if (wifiLock?.isHeld != true) {
            wifiLock = (getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$TAG:wifi")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        if (wakeLock?.isHeld != true) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:wake")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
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
        const val ACTION_ENSURE_STARTED = "com.camtransfer.runtime.ENSURE_STARTED"
        const val ACTION_DISCONNECT = "com.camtransfer.runtime.DISCONNECT"
        const val ACTION_STOP_IF_IDLE = "com.camtransfer.runtime.STOP_IF_IDLE"
        private const val TAG = "CameraRuntimeService"
        private const val DATABASE_NAME = "camtransfer-runtime.db"
        private const val CHANNEL_ID = "camera_runtime"
        private const val NOTIFICATION_ID = 4301
    }
}
