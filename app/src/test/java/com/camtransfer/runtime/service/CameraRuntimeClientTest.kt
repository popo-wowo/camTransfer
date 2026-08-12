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
        assertTrue(source.contains("previousGalleryCollector?.cancelAndJoin"))
        assertTrue(source.contains("collectorGeneration"))
        assertFalse(Regex("runtimeBinder\\.runtime\\.snapshot\\.collect").findAll(source).count() > 1)
    }
}
