package com.camtransfer.protocol

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PtpCheckedThumbnailTest {
    @Test
    fun rejectedObjectInfoCannotFallThroughToUncheckedThumbnail() = runBlocking {
        val handle = 7
        // A complete InvalidObjectHandle response for the first transaction.
        val socket = FakeSocket(ByteArrayInputStream(byteArrayOf(
            12, 0, 0, 0, 3, 0, 9, 0x20, 1, 0, 0, 0,
        )))
        val connection = PtpConnection().apply {
            openTransportOnce(socketFactory = QueueSocketFactory(socket))
        }
        var validations = 0
        val error = runCatching {
            PtpCommands(connection).getThumbWithInfo(handle) { validations++ }
        }.exceptionOrNull()

        assertTrue(error is PtpOperationRejectedException)
        assertEquals(PtpResponseCode.INVALID_OBJECT_HANDLE, (error as PtpOperationRejectedException).responseCode)
        assertEquals(0, validations)
        assertArrayEquals(
            PtpPacketBuilder.buildCameraVendorLegacyOperationRequest(PtpOpCode.GET_OBJECT_INFO, 1, listOf(handle)),
            socket.output.toByteArray(),
        )
    }
}
