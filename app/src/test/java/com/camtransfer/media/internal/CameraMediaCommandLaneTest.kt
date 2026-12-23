package com.camtransfer.media.internal

import com.camtransfer.media.CameraMediaCommandPriority
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraMediaCommandLaneTest {
    @Test
    fun cancellingActiveMetadataDuringLockContentionStillReleasesLane() = runTest {
        val lock = Mutex()
        val lane = CameraMediaCommandLane(lock)
        val calls = mutableListOf<String>()
        val metadata = launch {
            lane.run(CameraMediaCommandPriority.OBJECT_DETAILS) {
                calls += "metadata"
                awaitCancellation()
            }
        }
        runCurrent()
        lock.lock()
        try {
            metadata.cancel()
            runCurrent()
        } finally {
            lock.unlock()
        }
        metadata.join()
        withTimeout(1_000) {
            lane.run(CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE) { calls += "download" }
        }
        assertEquals(listOf("metadata", "download"), calls)
    }

    @Test
    fun cancelledQueuedThumbnailCannotConsumeGrantAheadOfPreviewOrDownload() = runTest {
        val lock = Mutex()
        val lane = CameraMediaCommandLane(lock)
        val calls = mutableListOf<String>()
        val metadata = launch {
            lane.run(CameraMediaCommandPriority.OBJECT_DETAILS) {
                calls += "metadata"
                awaitCancellation()
            }
        }
        runCurrent()
        val thumbnail = launch {
            lane.run(CameraMediaCommandPriority.VISIBLE_THUMBNAIL) { calls += "thumbnail" }
        }
        runCurrent()
        lock.lock()
        try {
            thumbnail.cancel()
            runCurrent()
        } finally {
            lock.unlock()
        }
        thumbnail.join()
        metadata.cancel()
        metadata.join()
        withTimeout(1_000) {
            lane.run(CameraMediaCommandPriority.EXPLICIT_PREVIEW) { calls += "HD" }
            lane.run(CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE) { calls += "download" }
        }
        assertEquals(listOf("metadata", "HD", "download"), calls)
    }

    @Test
    fun cancellingBothDuringHandoffCannotStrandAGrant() = runTest {
        val lock = Mutex()
        val lane = CameraMediaCommandLane(lock)
        val calls = mutableListOf<String>()
        val metadata = launch {
            lane.run(CameraMediaCommandPriority.OBJECT_DETAILS) {
                calls += "metadata"
                awaitCancellation()
            }
        }
        runCurrent()
        val thumbnail = launch {
            lane.run(CameraMediaCommandPriority.VISIBLE_THUMBNAIL) { calls += "thumbnail" }
        }
        runCurrent()
        lock.lock()
        try {
            // Queue the owner cleanup before cancelling the waiter. The waiter will
            // already own the grant by the time its cancellation takes the mutex.
            metadata.cancel()
            runCurrent()
            thumbnail.cancel()
            runCurrent()
        } finally {
            lock.unlock()
        }
        metadata.join()
        thumbnail.join()
        withTimeout(1_000) {
            lane.run(CameraMediaCommandPriority.DOWNLOAD_EXCLUSIVE) { calls += "download" }
        }
        assertEquals(listOf("metadata", "download"), calls)
    }
}
