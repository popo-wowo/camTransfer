package com.camtransfer.runtime.service

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeClientTest {
    @Test
    fun temporaryDisconnectWaitsForAndroidRebindWithoutIssuingDuplicateBinds() = runTest {
        val lifecycle = CameraRuntimeClientBindingLifecycle()
        val first = lifecycle.beginBind()
        assertTrue(lifecycle.markBindCallIssued())
        lifecycle.bindAccepted()
        assertTrue(lifecycle.serviceConnected())
        first.await()
        lifecycle.serviceDisconnected()
        val pending = lifecycle.beginBind()
        assertSame(pending, lifecycle.beginBind())
        assertFalse(lifecycle.markBindCallIssued())
        assertFalse(pending.isCompleted)
        assertTrue(lifecycle.serviceConnected())
        pending.await()
        assertTrue(lifecycle.isBound())
        assertTrue(lifecycle.close())
        assertFalse(lifecycle.close())
    }

    @Test
    fun disconnectWhileWaitingStillReleasesOriginalBindingOnClose() = runTest {
        val lifecycle = CameraRuntimeClientBindingLifecycle()
        lifecycle.beginBind()
        assertTrue(lifecycle.markBindCallIssued())
        lifecycle.bindAccepted()
        lifecycle.serviceConnected()
        lifecycle.serviceDisconnected()
        val waiting = lifecycle.beginBind()
        assertTrue(lifecycle.close())
        assertTrue(runCatching { waiting.await() }.exceptionOrNull() is CameraRuntimeClientClosedException)
    }

    @Test
    fun serviceBinderIsPublishedBeforeBindAwaitersResume() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        val callback = source
            .substringAfter("override fun onServiceConnected")
            .substringBefore("override fun onServiceDisconnected")

        assertTrue(
            "binder must be assigned before serviceConnected completes the pending bind",
            callback.indexOf("binder = runtimeBinder") <
                callback.indexOf("bindingLifecycle.serviceConnected()"),
        )
    }

    @Test
    fun rejectedBindFailsAndClearsPendingAttemptForDeterministicRetry() = runTest {
        val lifecycle = CameraRuntimeClientBindingLifecycle()
        val first = lifecycle.beginBind()

        lifecycle.bindRejected(IllegalStateException("bindService returned false"))

        assertTrue(first.isCompleted)
        assertTrue(runCatching { first.await() }.exceptionOrNull() is IllegalStateException)
        val retry = lifecycle.beginBind()
        assertNotSame(first, retry)
        assertSame(retry, lifecycle.pendingBind())
    }

    @Test
    fun closeAfterBindInitiatedRequestsUnbindAndRejectsLateConnection() = runTest {
        val lifecycle = CameraRuntimeClientBindingLifecycle()
        val pending = lifecycle.beginBind()
        assertTrue(lifecycle.markBindCallIssued())
        lifecycle.bindAccepted()

        val shouldUnbind = lifecycle.close()

        assertTrue(shouldUnbind)
        assertTrue(runCatching { pending.await() }.exceptionOrNull() is CameraRuntimeClientClosedException)
        assertFalse(lifecycle.serviceConnected())
        assertFalse(lifecycle.isBound())
    }

    @Test
    fun serviceCollectorsHaveSingleOwnerAndAreCancelledBeforeRebind() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        assertTrue(source.contains("private var snapshotCollector: Job?"))
        assertTrue(source.contains("previousSnapshotCollector?.cancelAndJoin"))
        assertTrue(source.contains("private var galleryPresentationCollector: Job?"))
        assertTrue(source.contains("private var galleryIntentCollector: Job?"))
        assertTrue(source.contains("previousGalleryPresentationCollector?.cancelAndJoin"))
        assertTrue(source.contains("previousGalleryIntentCollector?.cancelAndJoin"))
        assertTrue(source.contains("collectorGeneration"))
        assertTrue(source.contains("generation == collectorGeneration"))
        assertFalse(Regex("runtimeBinder\\.runtime\\.snapshot\\.collect").findAll(source).count() > 1)
        assertFalse(Regex("runtimeBinder\\.runtime\\.galleryPresentation\\.collect").findAll(source).count() > 1)
        assertFalse(Regex("runtimeBinder\\.runtime\\.galleryIntents\\.collect").findAll(source).count() > 1)
    }

    @Test
    fun navigationEffectHasOneCollectorAndClientAcknowledgement() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()

        assertTrue(source.contains("runtimeBinder.runtime.navigationEffect.collect"))
        assertTrue(source.contains("runtime.acknowledgeNavigationEffect(effectID)"))
        assertTrue(source.contains("private var navigationEffectCollector: Job?"))
    }

    @Test
    fun disconnectRequestsOutOfBandCancellationAndUsesAStableUserIntentKey() {
        val source = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        val service = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt").readText()
        val viewModel = File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").readText()

        assertTrue(source.contains("runtime.requestConnectionCancellation()"))
        assertTrue(service.contains("CameraRuntimeServiceDisconnect.execute"))
        assertFalse(service.contains("idempotencyKey = \"notification-disconnect\""))
        assertFalse(service.contains("idempotencyKey = \"service-destroy-disconnect\""))
        assertTrue(viewModel.contains("idempotencyKey = disconnectIntentKeys.take(\"disconnect-user\")"))
        assertFalse(viewModel.contains("idempotencyKey = disconnectIntentKeys.take(\"disconnect-reset\")"))
        assertFalse(viewModel.contains("\"disconnect-user\", \"user-disconnect\""))
        assertFalse(viewModel.contains("\"disconnect-reset\", \"reset-pairing\""))
        assertTrue(source.contains("finally"))
        assertTrue(source.contains("runCatching { controller.stopIfIdle() }"))
    }

    @Test
    fun cameraCommandsAndForegroundLocalRecoveryUseDistinctAndroidServiceEntryPaths() {
        val client = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        val controller = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeServiceController.kt").readText()

        assertTrue(client.contains("controller.ensureCameraForegroundStarted()"))
        assertTrue(client.contains("suspend fun bindForForegroundLocalRecovery()"))
        assertTrue(client.contains("Intent(appContext, CameraRuntimeService::class.java)"))
        assertTrue(client.contains("Context.BIND_AUTO_CREATE"))
        assertFalse(client.substringAfter("suspend fun bindForForegroundLocalRecovery()")
            .substringBefore("suspend fun send(").contains("ensureCameraForegroundStarted"))
        assertTrue(controller.contains("fun ensureCameraForegroundStarted()"))
        assertTrue(controller.contains("ACTION_ENSURE_CAMERA_FOREGROUND"))
        assertTrue(client.contains("bindingLifecycle.bindRejected"))
        assertTrue(client.contains("if (bindingLifecycle.close()) appContext.unbindService(connection)"))
        assertTrue(client.contains("if (!bindingLifecycle.serviceConnected()) {"))
    }

    @Test
    fun clientForwardsForegroundTruthThroughTheRuntimeInterfaceWithoutImplementationCasts() {
        val client = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        val runtime = File("src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt").readText()

        assertTrue(runtime.contains("suspend fun setAppForeground(isForeground: Boolean)"))
        assertTrue(client.contains(".runtime.setAppForeground(false)"))
        assertTrue(client.contains(".runtime.setAppForeground(true)"))
        assertFalse(client.contains("DefaultCameraSessionRuntime"))
    }
}
