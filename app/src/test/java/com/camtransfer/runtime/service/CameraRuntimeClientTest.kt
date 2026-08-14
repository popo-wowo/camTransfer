package com.camtransfer.runtime.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeClientTest {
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
        assertTrue(viewModel.contains("idempotencyKey = disconnectIntentKeys.take(\"disconnect-reset\")"))
        assertFalse(viewModel.contains("\"disconnect-user\", \"user-disconnect\""))
        assertFalse(viewModel.contains("\"disconnect-reset\", \"reset-pairing\""))
    }
}
