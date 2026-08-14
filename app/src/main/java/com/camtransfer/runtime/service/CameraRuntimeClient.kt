package com.camtransfer.runtime.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.gallery.CameraGallerySession
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class CameraRuntimeClient(
    context: Context,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val controller = CameraRuntimeServiceController(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
    val snapshot: StateFlow<CameraRuntimeSnapshot> = _snapshot.asStateFlow()
    private val _gallerySession = MutableStateFlow<CameraGallerySession?>(null)
    val gallerySession: StateFlow<CameraGallerySession?> = _gallerySession.asStateFlow()
    private var binder: CameraRuntimeService.RuntimeBinder? = null
    private var bound = false
    private var pendingBind: CompletableDeferred<Unit>? = null
    private var snapshotCollector: Job? = null
    private var galleryCollector: Job? = null
    private var collectorGeneration = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val runtimeBinder = service as CameraRuntimeService.RuntimeBinder
            binder = runtimeBinder
            bound = true
            val generation = ++collectorGeneration
            val previousSnapshotCollector = snapshotCollector
            val previousGalleryCollector = galleryCollector
            previousSnapshotCollector?.cancel()
            previousGalleryCollector?.cancel()
            snapshotCollector = null
            galleryCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryCollector?.cancelAndJoin()
                if (generation != collectorGeneration || binder !== runtimeBinder) return@launch
                snapshotCollector = launch {
                    runtimeBinder.runtime.snapshot.collect {
                        if (generation == collectorGeneration) _snapshot.value = it
                    }
                }
                galleryCollector = launch {
                    runtimeBinder.runtime.gallerySession.collect {
                        if (generation == collectorGeneration) _gallerySession.value = it
                    }
                }
            }
            pendingBind?.complete(Unit)
            pendingBind = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            bound = false
            collectorGeneration += 1
            val previousSnapshotCollector = snapshotCollector
            val previousGalleryCollector = galleryCollector
            previousSnapshotCollector?.cancel()
            previousGalleryCollector?.cancel()
            snapshotCollector = null
            galleryCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryCollector?.cancelAndJoin()
            }
            _snapshot.value = CameraRuntimeSnapshot.initial()
            _gallerySession.value = null
        }
    }

    suspend fun bind() {
        if (bound) return
        pendingBind?.let { it.await(); return }
        val ready = CompletableDeferred<Unit>()
        pendingBind = ready
        check(
            appContext.bindService(
                Intent(appContext, CameraRuntimeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            ),
        ) { "failed to bind CameraRuntimeService" }
        ready.await()
    }

    suspend fun send(
        command: CameraRuntimeCommand,
        idempotencyKey: String,
        payloadFingerprint: String,
    ): CameraRuntimeCommandResult {
        if (CameraRuntimeServiceStartPolicy.requiresStartedService(command)) controller.ensureStarted()
        bind()
        val runtime = requireNotNull(binder).runtime
        if (command is CameraRuntimeCommand.Disconnect) runtime.requestConnectionCancellation()
        return runtime.send(
            CameraRuntimeCommandEnvelope(
                commandID = UUID.randomUUID(),
                idempotencyKey = idempotencyKey,
                payloadFingerprint = payloadFingerprint,
                command = command,
            ),
        )
    }

    override fun close() {
        if (bound) appContext.unbindService(connection)
        bound = false
        binder = null
        collectorGeneration += 1
        snapshotCollector?.cancel()
        galleryCollector?.cancel()
        snapshotCollector = null
        galleryCollector = null
        scope.cancel()
        controller.stopIfIdle()
    }
}
