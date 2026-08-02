package com.camtransfer.media.wifi

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.UnexpectedCameraIdentityException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorWifiCameraSessionFactoryTest {

    @Test
    fun opensTransportThenReturnsOperationsForStrictlyMatchedCamera() = runBlocking {
        val events = mutableListOf<String>()
        val operations = StubOperations()
        val identity = identity(generation = 3)
        val factory = VendorWifiCameraSessionFactory(
            openTransport = { events += "open" },
            currentCameraID = { "camera-a" },
            operationsFactory = {
                events += "operations"
                operations
            },
        )

        val pending = factory.open(context(identity, currentGeneration = 3))

        assertEquals(listOf("open", "operations"), events)
        assertEquals("camera-a", pending.cameraID)
        assertSame(operations, pending.operations)
        assertTrue(pending.capabilities.supportsStreamingWrite)
    }

    @Test
    fun rejectsCameraIdentityChangeAfterTransportOpen() = runBlocking {
        val identity = identity(generation = 7)
        val factory = VendorWifiCameraSessionFactory(
            openTransport = { },
            currentCameraID = { "camera-b" },
            operationsFactory = { StubOperations() },
        )

        val failure = runCatching {
            factory.open(context(identity, currentGeneration = 7))
        }.exceptionOrNull()

        assertTrue(failure is UnexpectedCameraIdentityException)
    }

    private fun context(
        identity: CameraSessionIdentity,
        currentGeneration: Long,
    ): CameraSessionOpenContext = CameraSessionOpenContext(
        expectedCameraID = identity.cameraID,
        identity = identity,
        currentGeneration = { currentGeneration },
    )

    private fun identity(generation: Long) = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )

    private class StubOperations : CameraTransportOperations {
        override suspend fun queryCatalog(context: CameraCommandContext, query: CameraCatalogQuery): CameraCatalogSnapshot = error("unused")
        override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
        override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
        override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
        override suspend fun writeOriginal(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
        override suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
        override suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED
        override suspend fun close(reason: String): PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED
    }
}
