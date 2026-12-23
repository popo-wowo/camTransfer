package com.camtransfer.protocol

import com.camtransfer.media.CameraMediaTransportFailurePolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpSessionWireTest {
    private fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    private fun ok(tid: Int, code: Int = PtpResponseCode.OK) = word(12) + word(3 or (code shl 16)) + word(tid)
    private fun data(tid: Int, bytes: ByteArray, op: Int = PtpOpCode.GET_DEVICE_PROP_VALUE) =
        word(12 + bytes.size) + word(2 or (op shl 16)) + word(tid) + bytes
    private fun property(tid: Int, bytes: ByteArray) = data(tid, bytes) + ok(tid)
    private fun versions(first: ByteArray, second: ByteArray) =
        property(1, word(0)) + property(2, word(0)) + ok(3) + property(4, first) + property(5, second)

    private suspend fun opened(input: ByteArray): Pair<PtpConnection, FakeSocket> {
        val socket = FakeSocket(ByteArrayInputStream(input))
        val connection = PtpConnection()
        connection.openTransportOnce(socketFactory = QueueSocketFactory(socket))
        return connection to socket
    }

    @Test
    fun onlyMatchingVersionsAreWrittenInTheActualBootstrap() = runBlocking {
        for (v in 1..3) {
            val (connection, socket) = opened(versions(word(v), word(v)) + ok(6) + property(7, word(0)))
            val inspected = connection.inspectCameraVendorGalleryFunctionOnce()
            val offset = socket.output.size()
            connection.bootstrapCameraVendorGallerySessionOnce(inspected)
            val bytes = ByteBuffer.wrap(socket.output.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0xDF28, bytes.getInt(offset + 12))
            assertEquals(v, bytes.getInt(offset + 16 + 12))
        }
    }

    @Test
    fun invalidVersionNeverStartsBootstrap() = runBlocking {
        for ((first, second) in listOf(
            word(1) to word(2), word(0) to word(0), word(4) to word(4),
            byteArrayOf(2) to byteArrayOf(2), word(3) to word(3) + word(0), word(-1) to word(-1),
        )) {
            val (connection, socket) = opened(versions(first, second))
            val failure = runCatching { connection.confirmCameraVendorGalleryMode() }.exceptionOrNull()
            assertTrue("Expected validation failure, got $failure", failure is IllegalArgumentException)
            assertFalse(connection.isConnected)
            assertEquals((if (first.size == 4) 5 else 4) * 16 + 14, socket.output.size())
        }
    }

    @Test
    fun forgedVersionIsRejectedBeforeWriting() = runBlocking {
        val (connection, socket) = opened(versions(word(1), word(1)))
        val inspected = connection.inspectCameraVendorGalleryFunctionOnce()
        val before = socket.output.size()
        val result = runCatching { connection.bootstrapCameraVendorGallerySessionOnce(inspected.copy(selectedFunctionVersion = 3u)) }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, socket.output.size())
    }

    @Test
    fun optionalRejectionPreservesSyncButSessionErrorsRequireFreshTransport() = runBlocking {
        val (connection, socket) = opened(ok(1) + ok(2, PtpResponseCode.OPERATION_NOT_SUPPORTED) +
            ok(3, PtpResponseCode.SESSION_NOT_OPEN))
        connection.openSessionOnce()
        assertTrue(runCatching { connection.readDeviceProperty(0xDF28) }.isFailure)
        assertTrue(connection.isConnected)
        val error = runCatching { connection.readDeviceProperty(0xDF28) }.exceptionOrNull()
        assertTrue(CameraMediaTransportFailurePolicy.isFatal(requireNotNull(error)))
        assertTrue(socket.closed)
        val next = FakeSocket(ByteArrayInputStream(ok(1)))
        connection.openTransportOnce(socketFactory = QueueSocketFactory(next))
        assertEquals(1, connection.openSessionOnce().response.transactionId)
        assertTrue(connection.isConnected)
    }

    @Test
    fun writeRejectionDoesNotContinueToAccessQuery() = runBlocking {
        val (connection, socket) = opened(versions(word(2), word(2)) + ok(6, PtpResponseCode.OPERATION_NOT_SUPPORTED))
        val failure = runCatching { connection.confirmCameraVendorGalleryMode() }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("0x2005"))
        assertFalse(connection.isConnected)
        assertEquals(5 * 16 + 14 + 32, socket.output.size())
    }

    @Test
    fun terminalMismatchInvalidatesOpenSessionAndIsFatalToMediaScheduler() = runBlocking {
        val (connection, socket) = opened(ok(1) + data(2, word(9)) + ok(1))
        connection.openSessionOnce()
        val failure = runCatching { connection.readDeviceProperty(0xDF28, 1000) }.exceptionOrNull()
        assertTrue(failure is PtpTransactionMismatchException)
        assertTrue(CameraMediaTransportFailurePolicy.isFatal(requireNotNull(failure)))
        assertFalse(connection.isConnected)
        assertTrue(socket.closed)
        val written = socket.output.size()
        assertTrue(runCatching { connection.openSessionOnce() }.isFailure)
        assertEquals(written, socket.output.size())
    }

    @Test
    fun truncatedDataAndResponseNeverLeaveAReusableSession() = runBlocking {
        for (tail in listOf(word(16) + word(2), data(2, word(3)) + word(12))) {
            val (connection, socket) = opened(ok(1) + tail)
            connection.openSessionOnce()
            val error = runCatching { connection.readDeviceProperty(0xDF28) }.exceptionOrNull()
            assertTrue(error is java.io.EOFException)
            assertTrue(socket.closed)
            assertFalse(connection.isConnected)
        }
    }

    @Test
    fun thumbnailMustPropagateTransportLossRatherThanReportMissingMedia() = runBlocking {
        val (connection, socket) = opened(ok(1) + ok(2, PtpResponseCode.OPERATION_NOT_SUPPORTED) + ok(1))
        connection.openSessionOnce()
        val failure = runCatching { PtpCommands(connection).getThumb(4) }.exceptionOrNull()
        assertTrue(failure is PtpTransactionMismatchException)
        assertTrue(socket.closed)
    }

    @Test
    fun staleWriteAckClosesSession() = runBlocking {
        val (connection, socket) = opened(ok(1) + ok(1))
        connection.openSessionOnce()
        val error = runCatching { connection.setDevicePropertyUInt32(0xDF28, 2) }.exceptionOrNull()
        assertTrue(error is PtpTransactionMismatchException)
        assertTrue(socket.closed)
        assertFalse(connection.isConnected)
    }

    @Test
    fun nested9053PreservesOuterTidAndRejectsMismatchedInnerTid() = runBlocking {
        val op = PtpOpCode.CAMERA_VENDOR_GET_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE
        for (tid in listOf(1, 9)) {
            val body = word(1) + word(27) + byteArrayOf(9) + "20261220\u0000".toByteArray(Charsets.UTF_16LE) + word(1)
            val envelope = word(1) + data(tid, body, op)
            val (connection, socket) = opened(data(1, envelope.copyOf(envelope.size - 16), op) +
                envelope.takeLast(16).toByteArray() + ok(1))
            val result = runCatching { connection.sendCommandGetData(op) }
            if (tid == 1) assertArrayEquals(body, result.getOrThrow())
            else {
                assertTrue(result.exceptionOrNull() is PtpTransactionMismatchException)
                assertTrue(socket.closed)
            }
        }
    }
}
