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
import com.camtransfer.runtime.CameraRuntimeNavigationEffect
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryPresentation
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
    private val binding = CameraRuntimeServiceBinding(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
    val snapshot: StateFlow<CameraRuntimeSnapshot> = _snapshot.asStateFlow()
    private val _galleryPresentation = MutableStateFlow(CameraGalleryPresentation.empty())
    val galleryPresentation: StateFlow<CameraGalleryPresentation> = _galleryPresentation.asStateFlow()
    private val _galleryIntents = MutableStateFlow<CameraGalleryIntentGateway?>(null)
    val galleryIntents: StateFlow<CameraGalleryIntentGateway?> = _galleryIntents.asStateFlow()
    private val _navigationEffect = MutableStateFlow<CameraRuntimeNavigationEffect?>(null)
    val navigationEffect: StateFlow<CameraRuntimeNavigationEffect?> = _navigationEffect.asStateFlow()
    private var binder: CameraRuntimeService.RuntimeBinder? = null
    private var bound = false
    @Volatile
    private var appForeground = false
    private var pendingBind: CompletableDeferred<Unit>? = null
    private var snapshotCollector: Job? = null
    private var galleryPresentationCollector: Job? = null
    private var galleryIntentCollector: Job? = null
    private var navigationEffectCollector: Job? = null
    private var collectorGeneration = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val runtimeBinder = service as CameraRuntimeService.RuntimeBinder
            binder = runtimeBinder
            bound = true
            val generation = ++collectorGeneration
            val previousSnapshotCollector = snapshotCollector
            val previousGalleryPresentationCollector = galleryPresentationCollector
            val previousGalleryIntentCollector = galleryIntentCollector
            val previousNavigationEffectCollector = navigationEffectCollector
            previousSnapshotCollector?.cancel()
            previousGalleryPresentationCollector?.cancel()
            previousGalleryIntentCollector?.cancel()
            previousNavigationEffectCollector?.cancel()
            snapshotCollector = null
            galleryPresentationCollector = null
            galleryIntentCollector = null
            navigationEffectCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryPresentationCollector?.cancelAndJoin()
                previousGalleryIntentCollector?.cancelAndJoin()
                previousNavigationEffectCollector?.cancelAndJoin()
                if (generation != collectorGeneration || binder !== runtimeBinder) return@launch
                snapshotCollector = launch {
                    runtimeBinder.runtime.snapshot.collect {
                        if (generation == collectorGeneration) _snapshot.value = it
                    }
                }
                galleryPresentationCollector = launch {
                    runtimeBinder.runtime.galleryPresentation.collect {
                        if (generation == collectorGeneration) _galleryPresentation.value = it
                    }
                }
                galleryIntentCollector = launch {
                    runtimeBinder.runtime.galleryIntents.collect {
                        if (generation == collectorGeneration) _galleryIntents.value = it
                    }
                }
                navigationEffectCollector = launch {
                    runtimeBinder.runtime.navigationEffect.collect {
                        if (generation == collectorGeneration) _navigationEffect.value = it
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
            val previousGalleryPresentationCollector = galleryPresentationCollector
            val previousGalleryIntentCollector = galleryIntentCollector
            val previousNavigationEffectCollector = navigationEffectCollector
            previousSnapshotCollector?.cancel()
            previousGalleryPresentationCollector?.cancel()
            previousGalleryIntentCollector?.cancel()
            previousNavigationEffectCollector?.cancel()
            snapshotCollector = null
            galleryPresentationCollector = null
            galleryIntentCollector = null
            navigationEffectCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryPresentationCollector?.cancelAndJoin()
                previousGalleryIntentCollector?.cancelAndJoin()
                previousNavigationEffectCollector?.cancelAndJoin()
            }
            _snapshot.value = CameraRuntimeSnapshot.initial()
            _galleryPresentation.value = CameraGalleryPresentation.empty()
            _galleryIntents.value = null
            _navigationEffect.value = null
        }
    }

    suspend fun bind() {
        if (bound) return
        pendingBind?.let { it.await(); return }
        val ready = CompletableDeferred<Unit>()
        pendingBind = ready
        check(
            binding.bind(connection),
        ) { "failed to bind CameraRuntimeService" }
        ready.await()
    }

    suspend fun bindForForegroundLocalRecovery() {
        bind()
        if (appForeground) requireNotNull(binder).runtime.setAppForeground(true)
    }

    suspend fun setAppForeground(isForeground: Boolean) {
        appForeground = isForeground
        if (isForeground) {
            bindForForegroundLocalRecovery()
        } else if (bound) {
            requireNotNull(binder).runtime.setAppForeground(false)
        }
    }

    suspend fun send(
        command: CameraRuntimeCommand,
        idempotencyKey: String,
        payloadFingerprint: String,
    ): CameraRuntimeCommandResult {
        if (CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(command)) {
            controller.ensureCameraForegroundStarted()
        }
        bind()
        val runtime = requireNotNull(binder).runtime
        return try {
            if (command is CameraRuntimeCommand.Disconnect) runtime.requestConnectionCancellation()
            runtime.send(
                CameraRuntimeCommandEnvelope(
                    commandID = UUID.randomUUID(),
                    idempotencyKey = idempotencyKey,
                    payloadFingerprint = payloadFingerprint,
                    command = command,
                ),
            )
        } finally {
            runCatching { controller.stopIfIdle() }
        }
    }

    suspend fun acknowledgeNavigationEffect(effectID: Long) {
        bind()
        val runtime = requireNotNull(binder).runtime
        runtime.acknowledgeNavigationEffect(effectID)
    }

    override fun close() {
        if (bound) appContext.unbindService(connection)
        bound = false
        binder = null
        collectorGeneration += 1
        snapshotCollector?.cancel()
        galleryPresentationCollector?.cancel()
        galleryIntentCollector?.cancel()
        navigationEffectCollector?.cancel()
        snapshotCollector = null
        galleryPresentationCollector = null
        galleryIntentCollector = null
        navigationEffectCollector = null
        scope.cancel()
        controller.stopIfIdle()
    }
}

internal class CameraRuntimeServiceBinding(context: Context) {
    private val appContext = context.applicationContext

    fun bind(connection: ServiceConnection): Boolean = appContext.bindService(
        Intent(appContext, CameraRuntimeService::class.java),
        connection,
        Context.BIND_AUTO_CREATE,
    )
}
