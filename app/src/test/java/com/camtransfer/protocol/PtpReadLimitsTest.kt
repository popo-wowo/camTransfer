package com.camtransfer.protocol

import com.camtransfer.media.CameraMediaTransportFailurePolicy
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PtpReadLimitsTest {
    @Test
    fun oversizedInitIsRejectedBeforeReadingBody() = runBlocking {
        val socket = FakeSocket((word(PtpReadLimits.CONTROL_PACKET_BYTES + 1) +
            word(PtpPacketType.INIT_COMMAND_ACK)).inputStream())
        val connection = open(socket)
        val result = runCatching {
            connection.initializePtpOnce(CameraVendorPtpInitPolicy.legacyInitVariants().first())
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun oversizedLegacyFrameDoesNotAllocateOrReadItsBody() = runBlocking {
        for (header in listOf(
            word(PtpReadLimits.LEGACY_PACKET_BYTES + 1),
            word(PtpReadLimits.CONTROL_PACKET_BYTES + 1) + word(3),
        )) {
            val socket = FakeSocket(header.inputStream())
            val connection = open(socket)
            val error = runCatching { connection.sendCommandGetData(PtpOpCode.GET_DEVICE_INFO) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(CameraMediaTransportFailurePolicy.isFatal(requireNotNull(error)))
            assertTrue(socket.closed)
        }
    }

    @Test
    fun matchingTransactionWithDifferentDataOperationIsRejected() = runBlocking {
        val socket = FakeSocket((frame(1, byteArrayOf(7), PtpOpCode.GET_OBJECT_INFO) + ok(1)).inputStream())
        val connection = open(socket)
        val error = runCatching { connection.sendCommandGetData(PtpOpCode.GET_THUMB) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("opcode mismatch"))
        assertTrue(socket.closed)
    }

    @Test
    fun oversizedAggregateFailsBeforeReadingNextPayload() = runBlocking {
        val size = 256 * 1024
        val chunk = frame(1, ByteArray(size))
        val streams = List(PtpReadLimits.TRANSACTION_DATA_BYTES / size) { chunk.inputStream() } +
            (word(13) + word(2)).inputStream()
        val socket = FakeSocket(SequenceInputStream(Collections.enumeration(streams)))
        val connection = open(socket)
        val error = runCatching { connection.sendCommandGetData(PtpOpCode.GET_PARTIAL_OBJECT) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("budget exceeded"))
        assertTrue(socket.closed)
    }

    @Test
    fun dataBudgetResetsForEachPartialObjectCommand() = runBlocking {
        val chunk = ByteArray(CameraVendorReferenceApp.PARTIAL_FILE_READ_SIZE)
        val count = PtpReadLimits.TRANSACTION_DATA_BYTES / chunk.size + 1
        val streams = (1..count).map { tid ->
            (frame(tid, chunk) + ok(tid)).inputStream()
        }
        val socket = FakeSocket(SequenceInputStream(Collections.enumeration(streams)))
        val commands = PtpCommands(open(socket))
        repeat(count) {
            assertEquals(chunk.size, commands.getPartialObject(7, it * chunk.size, chunk.size).size)
        }
    }

    @Test
    fun opaqueKind21DoesNotAssumeKindTwoOpcodeLayout() {
        val input = word(13) + word(21) + word(1) + byteArrayOf(42)
        val decoded = CameraVendorLegacyPacketDecoder.decode(input, expectedOpCode = PtpOpCode.GET_THUMB)
        assertEquals(42, decoded.payload.single().toInt())
        assertEquals(1, decoded.transactionId)
    }

    private suspend fun open(socket: FakeSocket) = PtpConnection().apply {
        openTransportOnce(socketFactory = QueueSocketFactory(socket))
    }

    private fun frame(tid: Int, body: ByteArray, op: Int = PtpOpCode.GET_PARTIAL_OBJECT) =
        word(12 + body.size) + word(2 or (op shl 16)) + word(tid) + body

    private fun ok(tid: Int) = word(12) + word(3 or (PtpResponseCode.OK shl 16)) + word(tid)
    private fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
