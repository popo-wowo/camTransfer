package com.camtransfer.runtime

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMutationCoordinatorTest {

    @Test
    fun onlyOneSessionMutationRunsAtATimeAndInstallIsAtomic() = runBlocking {
        val firstStarted = CompletableDeferred<CameraSessionOpenContext>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var opens = 0
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                opens += 1
                if (opens == 1) {
                    firstStarted.complete(context)
                    releaseFirst.await()
                } else {
                    secondStarted.complete(Unit)
                }
                pending(context.expectedCameraID)
            },
        )

        val first = async { coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP) }
        firstStarted.await()
        assertNull(coordinator.currentSession())

        val second = async { coordinator.connect("camera-b", CameraTransportKind.WIFI_PTP) }
        assertFalse(secondStarted.isCompleted)

        releaseFirst.complete(Unit)
        val firstSession = first.await()

        val secondSession = second.await()
        assertEquals("camera-a", firstSession.identity.cameraID)
        assertEquals("camera-b", secondSession.identity.cameraID)
        assertSame(secondSession, coordinator.currentSession())
        assertTrue(secondStarted.isCompleted)
    }

    @Test
    fun staleCallbacksAndUnexpectedCameraIdentityAreRejected() = runBlocking {
        lateinit var firstContext: CameraSessionOpenContext
        val staleOperations = RecordingTransportOperations()
        var opens = 0
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                opens += 1
                if (opens == 1) {
                    firstContext = context
                    PendingCameraSession("camera-a", CameraMediaCapabilities.wifiPtpDefaults(), staleOperations)
                } else {
                    pending("camera-wrong")
                }
            },
        )

        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        assertTrue(firstContext.acceptsCallback("camera-a"))
        coordinator.disconnect("switch-camera")
        assertFalse(firstContext.acceptsCallback("camera-a"))

        val failure = runCatching {
            coordinator.connect("camera-b", CameraTransportKind.WIFI_PTP)
        }.exceptionOrNull()

        assertTrue(failure is UnexpectedCameraIdentityException)
        assertNull(coordinator.currentSession())
    }

    @Test
    fun disconnectFencesThenCancelsChildrenBeforePhysicalClose() = runBlocking {
        val events = mutableListOf<String>()
        lateinit var openContext: CameraSessionOpenContext
        val operations = RecordingTransportOperations(onClose = { events += "physical-close" })
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                openContext = context
                PendingCameraSession("camera-a", CameraMediaCapabilities.wifiPtpDefaults(), operations)
            },
            children = object : ActiveSessionChildren {
                override suspend fun cancelAndJoin(identity: CameraSessionIdentity) {
                    assertFalse(openContext.acceptsCallback(identity.cameraID))
                    events += "children-cancel-join"
                }
            },
        )

        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        val outcome = coordinator.disconnect("user-exit")

        assertEquals(PhysicalCleanupOutcome.CLOSED, outcome)
        assertEquals(listOf("children-cancel-join", "physical-close"), events)
        assertNull(coordinator.currentSession())
    }

    @Test
    fun repeatedDisconnectSharesOnePhysicalTerminationResult() = runBlocking {
        val closeStarted = CompletableDeferred<Unit>()
        val releaseClose = CompletableDeferred<Unit>()
        val operations = RecordingTransportOperations(
            onClose = {
                closeStarted.complete(Unit)
                releaseClose.await()
            },
        )
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { pending(it.expectedCameraID, operations) },
        )
        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)

        val first = async { coordinator.disconnect("first") }
        closeStarted.await()
        val second = async { coordinator.disconnect("second") }
        releaseClose.complete(Unit)

        assertEquals(PhysicalCleanupOutcome.CLOSED, first.await())
        assertEquals(PhysicalCleanupOutcome.CLOSED, second.await())
        assertEquals(1, operations.closeCount)
    }

    private fun pending(
        cameraID: String,
        operations: CameraTransportOperations = RecordingTransportOperations(),
    ): PendingCameraSession = PendingCameraSession(
        cameraID = cameraID,
        capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
        operations = operations,
    )

    private class RecordingTransportOperations(
        private val onClose: suspend () -> Unit = {},
    ) : CameraTransportOperations {
        var closeCount = 0

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot = error("not used")

        override suspend fun readObjectInfo(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): CameraObjectDetails = error("not used")

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not used")

        override suspend fun readPreview(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not used")

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not used")

        override suspend fun writeCompressed(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not used")

        override suspend fun drainCancelledCommand(
            context: CameraCommandContext,
        ): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED

        override suspend fun close(reason: String): PhysicalCleanupOutcome {
            closeCount += 1
            onClose()
            return PhysicalCleanupOutcome.CLOSED
        }
    }
}
