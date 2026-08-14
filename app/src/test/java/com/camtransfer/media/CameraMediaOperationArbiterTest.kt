package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMediaOperationArbiterTest {

    @Test
    fun pendingDownloadExclusiveRevokesSharedAdmissionBeforeChildrenJoin() = runBlocking {
        val arbiter = CameraMediaOperationArbiter(identity())
        val shared = arbiter.acquireGalleryShared("thumbnail")
        val joinStarted = CompletableDeferred<Unit>()
        val allowJoinToFinish = CompletableDeferred<Unit>()

        val exclusive = async {
            arbiter.acquireDownloadExclusive("batch-1") {
                joinStarted.complete(Unit)
                allowJoinToFinish.await()
            }
        }

        joinStarted.await()

        assertTrue(arbiter.state.value is CameraMediaAdmissionState.PendingExclusive)
        assertTrue(runCatching { arbiter.requireValid(shared) }.isFailure)
        assertTrue(runCatching { arbiter.acquireGalleryShared("hd-preview") }.isFailure)

        allowJoinToFinish.complete(Unit)
        val downloadLease = exclusive.await()
        assertEquals(CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE, downloadLease.kind)

        arbiter.release(downloadLease)
        assertNotNull(arbiter.acquireGalleryShared("thumbnail-resumed"))
    }

    @Test
    fun secondExclusiveCannotSupersedeAnExistingPendingAcquisition() = runBlocking {
        val arbiter = CameraMediaOperationArbiter(identity())
        val joinStarted = CompletableDeferred<Unit>()
        val releaseJoin = CompletableDeferred<Unit>()
        val first = async {
            arbiter.acquireDownloadExclusive("batch-1") {
                joinStarted.complete(Unit)
                releaseJoin.await()
            }
        }
        joinStarted.await()

        val second = runCatching {
            arbiter.acquireCatalogReplacement("catalog-2") { }
        }.exceptionOrNull()

        assertTrue(second is CameraMediaAdmissionDenied)
        releaseJoin.complete(Unit)
        arbiter.release(first.await())
    }

    private fun identity() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 7,
    )
}
