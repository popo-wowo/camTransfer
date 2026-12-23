package com.camtransfer.runtime.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.camtransfer.AppPermissionPolicy
import kotlinx.coroutines.withTimeoutOrNull
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraRuntimeNavigationEffect
import com.camtransfer.gallery.CameraGalleryIntentGateway
import com.camtransfer.gallery.CameraGalleryPresentation
import com.camtransfer.download.CameraDownloadProgress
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
    private val _accessIssue = MutableStateFlow<CameraRuntimeAccessIssue?>(null)
    val accessIssue = _accessIssue.asStateFlow()

    fun dismissAccessIssue() { _accessIssue.value = null }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
    val snapshot: StateFlow<CameraRuntimeSnapshot> = _snapshot.asStateFlow()
    private val _galleryPresentation = MutableStateFlow(CameraGalleryPresentation.empty())
    val galleryPresentation: StateFlow<CameraGalleryPresentation> = _galleryPresentation.asStateFlow()
    private val _galleryIntents = MutableStateFlow<CameraGalleryIntentGateway?>(null)
    val galleryIntents: StateFlow<CameraGalleryIntentGateway?> = _galleryIntents.asStateFlow()
    private val _navigationEffect = MutableStateFlow<CameraRuntimeNavigationEffect?>(null)
    val navigationEffect: StateFlow<CameraRuntimeNavigationEffect?> = _navigationEffect.asStateFlow()
    private val _downloadProgress = MutableStateFlow<CameraDownloadProgress?>(null)
    val downloadProgress: StateFlow<CameraDownloadProgress?> = _downloadProgress.asStateFlow()
    private var binder: CameraRuntimeService.RuntimeBinder? = null
    private val bindingLifecycle = CameraRuntimeClientBindingLifecycle()
    @Volatile
    private var appForeground = false
    private var snapshotCollector: Job? = null
    private var galleryPresentationCollector: Job? = null
    private var galleryIntentCollector: Job? = null
    private var navigationEffectCollector: Job? = null
    private var downloadProgressCollector: Job? = null
    private var collectorGeneration = 0L

    private var connection: ServiceConnection = newConnection()

    private fun newConnection(): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (connection !== this) return
            val runtimeBinder = service as? CameraRuntimeService.RuntimeBinder ?: return retireBinding(this)
            if (binder === runtimeBinder) return
            val automaticReconnect = bindingLifecycle.awaitingSystemReconnect
            binder = runtimeBinder
            val generation = ++collectorGeneration
            if (!bindingLifecycle.serviceConnected()) {
                binder = null
                return
            }
            val previousSnapshotCollector = snapshotCollector
            val previousGalleryPresentationCollector = galleryPresentationCollector
            val previousGalleryIntentCollector = galleryIntentCollector
            val previousNavigationEffectCollector = navigationEffectCollector
            val previousDownloadProgressCollector = downloadProgressCollector
            previousSnapshotCollector?.cancel()
            previousGalleryPresentationCollector?.cancel()
            previousGalleryIntentCollector?.cancel()
            previousNavigationEffectCollector?.cancel()
            previousDownloadProgressCollector?.cancel()
            snapshotCollector = null
            galleryPresentationCollector = null
            galleryIntentCollector = null
            navigationEffectCollector = null
            downloadProgressCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryPresentationCollector?.cancelAndJoin()
                previousGalleryIntentCollector?.cancelAndJoin()
                previousNavigationEffectCollector?.cancelAndJoin()
                previousDownloadProgressCollector?.cancelAndJoin()
                if (generation != collectorGeneration || binder !== runtimeBinder) return@launch
                if (automaticReconnect && appForeground) {
                    launch { runtimeBinder.runtime.setAppForeground(true) }
                }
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
                downloadProgressCollector = launch {
                    runtimeBinder.runtime.downloadProgress.collect {
                        if (generation == collectorGeneration) _downloadProgress.value = it
                    }
                }
            }
        }

        override fun onBindingDied(name: ComponentName?) = retireBinding(this)
        override fun onNullBinding(name: ComponentName?) = retireBinding(this)

        override fun onServiceDisconnected(name: ComponentName?) {
            if (connection !== this) return
            binder = null
            bindingLifecycle.serviceDisconnected()
            collectorGeneration += 1
            val previousSnapshotCollector = snapshotCollector
            val previousGalleryPresentationCollector = galleryPresentationCollector
            val previousGalleryIntentCollector = galleryIntentCollector
            val previousNavigationEffectCollector = navigationEffectCollector
            val previousDownloadProgressCollector = downloadProgressCollector
            previousSnapshotCollector?.cancel()
            previousGalleryPresentationCollector?.cancel()
            previousGalleryIntentCollector?.cancel()
            previousNavigationEffectCollector?.cancel()
            previousDownloadProgressCollector?.cancel()
            snapshotCollector = null
            galleryPresentationCollector = null
            galleryIntentCollector = null
            navigationEffectCollector = null
            downloadProgressCollector = null
            scope.launch {
                previousSnapshotCollector?.cancelAndJoin()
                previousGalleryPresentationCollector?.cancelAndJoin()
                previousGalleryIntentCollector?.cancelAndJoin()
                previousNavigationEffectCollector?.cancelAndJoin()
                previousDownloadProgressCollector?.cancelAndJoin()
            }
            _snapshot.value = CameraRuntimeSnapshot.initial()
            _galleryPresentation.value = CameraGalleryPresentation.empty()
            _galleryIntents.value = null
            _navigationEffect.value = null
            _downloadProgress.value = null
        }
    }

    private fun retireBinding(retired: ServiceConnection) {
        if (retired !== connection) return
        retired.onServiceDisconnected(null)
        connection = newConnection()
        bindingLifecycle.bindRejected(IllegalStateException("Camera service binding ended"))
        runCatching { appContext.unbindService(retired) }
        _accessIssue.value = CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE
    }

    suspend fun bind(): Boolean {
        if (bindingLifecycle.isBound()) return true
        val requested = connection
        val ready = bindingLifecycle.beginBind()
        if (bindingLifecycle.markBindCallIssued()) {
            val accepted = try {
                binding.bind(requested)
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalStateException) {
                false
            }
            if (accepted) {
                bindingLifecycle.bindAccepted()
            } else {
                bindingLifecycle.bindRejected(IllegalStateException("failed to bind CameraRuntimeService"))
                connection = newConnection()
            }
        }
        val connected = try {
            withTimeoutOrNull(SERVICE_RESPONSE_TIMEOUT_MS) { ready.await(); true } ?: false
        } catch (error: IllegalStateException) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            false
        }
        if (!connected) {
            if (requested === connection && bindingLifecycle.pendingBind() === ready) retireBinding(requested)
            _accessIssue.value = CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE
        }
        return connected && requested === connection && binder != null
    }

    suspend fun bindForForegroundLocalRecovery() {
        val automaticReconnect = bindingLifecycle.awaitingSystemReconnect
        if (bind() && appForeground && !automaticReconnect) requireNotNull(binder).runtime.setAppForeground(true)
    }

    suspend fun setAppForeground(isForeground: Boolean) {
        if (appForeground == isForeground && bindingLifecycle.isBound()) return
        appForeground = isForeground
        if (isForeground) {
            bindForForegroundLocalRecovery()
        } else if (bindingLifecycle.isBound()) {
            requireNotNull(binder).runtime.setAppForeground(false)
        }
    }

    suspend fun send(
        command: CameraRuntimeCommand,
        idempotencyKey: String,
        payloadFingerprint: String,
    ): CameraRuntimeCommandResult {
        val commandID = UUID.randomUUID()
        fun denied(issue: CameraRuntimeAccessIssue): CameraRuntimeCommandResult.Failed {
            _accessIssue.value = issue
            return CameraRuntimeCommandResult.Failed(commandID, UUID.randomUUID(), IllegalStateException(issue.name))
        }
        val cameraCommand = CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(command)
        fun accessIssue() = CameraRuntimeServiceStartPolicy.accessIssue(
            command, appForeground, binder?.isForeground == true,
            cameraPermission = !cameraCommand || AppPermissionPolicy.hasCameraAccess(appContext),
        )
        accessIssue()?.let { return denied(it) }
        if (!bind()) return denied(CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE)
        val activeBinder = binder ?: return denied(CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE)
        val runtime = activeBinder.runtime
        val generation = collectorGeneration
        if (cameraCommand) activeBinder.beginCameraCommand()
        return try {
            accessIssue()?.let { return denied(it) }
            if (cameraCommand && !activeBinder.isForeground) {
                val promoted = withTimeoutOrNull(SERVICE_RESPONSE_TIMEOUT_MS) {
                    controller.ensureCameraForegroundStarted().await()
                }
                accessIssue()?.let { return denied(it) }
                if (promoted != true || !activeBinder.isForeground) {
                    return denied(CameraRuntimeAccessIssue.FOREGROUND_DENIED)
                }
            }
            if (generation != collectorGeneration || binder !== activeBinder) {
                return denied(CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE)
            }
            if (command is CameraRuntimeCommand.Disconnect) runtime.requestConnectionCancellation()
            runtime.send(
                CameraRuntimeCommandEnvelope(
                    commandID = commandID,
                    idempotencyKey = idempotencyKey,
                    payloadFingerprint = payloadFingerprint,
                    command = command,
                ),
            ).also {
                // Runtime.send waits for its event reducer; its collectors may
                // still be queued when the command caller resumes.
                if (generation == collectorGeneration && binder?.runtime === runtime) {
                    _snapshot.value = runtime.snapshot.value
                    _downloadProgress.value = runtime.downloadProgress.value
                }
            }
        } finally {
            if (cameraCommand) {
                if (binder === activeBinder) activeBinder.finishCameraCommand()
                else runCatching { controller.stopIfIdle() }
            }
        }
    }

    suspend fun acknowledgeNavigationEffect(effectID: Long) {
        if (!bind()) return
        val runtime = binder?.runtime ?: return
        runtime.acknowledgeNavigationEffect(effectID)
    }

    override fun close() {
        runCatching { if (bindingLifecycle.close()) appContext.unbindService(connection) }
        connection = newConnection()
        binder = null
        collectorGeneration += 1
        snapshotCollector?.cancel()
        galleryPresentationCollector?.cancel()
        galleryIntentCollector?.cancel()
        navigationEffectCollector?.cancel()
        downloadProgressCollector?.cancel()
        snapshotCollector = null
        galleryPresentationCollector = null
        galleryIntentCollector = null
        navigationEffectCollector = null
        downloadProgressCollector = null
        _downloadProgress.value = null
        scope.cancel()
        // onUnbind reevaluates idle state. Never start an idle service during teardown.
    }

    private companion object {
        const val SERVICE_RESPONSE_TIMEOUT_MS = 5_000L
    }
}

internal class CameraRuntimeClientClosedException : IllegalStateException("CameraRuntimeClient is closed")

internal class CameraRuntimeClientBindingLifecycle {
    private var pending: CompletableDeferred<Unit>? = null
    private var bindCallIssued = false
    private var bindAccepted = false
    private var bound = false
    private var closed = false
    var awaitingSystemReconnect = false
        private set

    fun beginBind(): CompletableDeferred<Unit> {
        check(!closed) { "CameraRuntimeClient is closed" }
        pending?.let { return it }
        return CompletableDeferred<Unit>().also {
            pending = it
            // A temporary disconnect retains Android's original registration.
            bindCallIssued = bindAccepted
        }
    }

    fun markBindCallIssued(): Boolean {
        if (closed || pending == null || bindCallIssued) return false
        bindCallIssued = true
        return true
    }

    fun bindAccepted() {
        if (!closed && bindCallIssued) bindAccepted = true
    }

    fun bindRejected(failure: Throwable) {
        pending?.completeExceptionally(failure)
        pending = null
        bindCallIssued = false
        bindAccepted = false
        awaitingSystemReconnect = false
        bound = false
    }

    fun serviceConnected(): Boolean {
        if (closed || !bindCallIssued) return false
        bound = true
        awaitingSystemReconnect = false
        pending?.complete(Unit)
        pending = null
        return true
    }

    fun serviceDisconnected() {
        awaitingSystemReconnect = bindAccepted
        bound = false
    }

    fun close(): Boolean {
        if (closed) return false
        val shouldUnbind = bindAccepted || bound
        closed = true
        bound = false
        pending?.completeExceptionally(CameraRuntimeClientClosedException())
        pending = null
        return shouldUnbind
    }

    fun pendingBind(): CompletableDeferred<Unit>? = pending

    fun isBound(): Boolean = bound && !closed
}

internal class CameraRuntimeServiceBinding(context: Context) {
    private val appContext = context.applicationContext

    fun bind(connection: ServiceConnection): Boolean = appContext.bindService(
        Intent(appContext, CameraRuntimeService::class.java),
        connection,
        Context.BIND_AUTO_CREATE,
    )
}
