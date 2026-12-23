package com.camtransfer.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpTransactionValidationTest {
    @Test
    fun operationResponseFromPreviousTransactionClosesTheTransport() = runBlocking {
        val socket = FakeSocket(ByteArrayInputStream(legacyResponse(transactionId = 9)))
        val connection = PtpConnection()
        connection.openTransportOnce(socketFactory = QueueSocketFactory(socket))

        val failure = runCatching {
            connection.sendCommand(PtpOpCode.GET_DEVICE_INFO)
        }.exceptionOrNull()

        assertTrue(failure is PtpTransactionMismatchException)
        assertEquals(1, (failure as PtpTransactionMismatchException).expectedTransactionId)
        assertEquals(9, failure.actualTransactionId)
        assertFalse(connection.isConnected)
        assertTrue(socket.closed)
    }

    @Test
    fun dataPacketFromPreviousTransactionCannotReachTheCaller() = runBlocking {
        val response = legacyDataPacket(transactionId = 9, payload = byteArrayOf(1, 2, 3)) +
            legacyResponse(transactionId = 1)
        val socket = FakeSocket(ByteArrayInputStream(response))
        val connection = PtpConnection()
        connection.openTransportOnce(socketFactory = QueueSocketFactory(socket))

        val failure = runCatching {
            connection.sendCommandGetData(PtpOpCode.GET_DEVICE_INFO)
        }.exceptionOrNull()

        assertTrue(failure is PtpTransactionMismatchException)
        assertEquals(1, (failure as PtpTransactionMismatchException).expectedTransactionId)
        assertEquals(9, failure.actualTransactionId)
        assertTrue(socket.closed)
    }

    @Test
    fun matchingDataAndTerminalResponsePreserveThePayload() = runBlocking {
        val response = legacyDataPacket(transactionId = 1, payload = byteArrayOf(1, 2, 3)) +
            legacyResponse(transactionId = 1)
        val socket = FakeSocket(ByteArrayInputStream(response))
        val connection = PtpConnection()
        connection.openTransportOnce(socketFactory = QueueSocketFactory(socket))

        assertEquals(
            byteArrayOf(1, 2, 3).toList(),
            connection.sendCommandGetData(PtpOpCode.GET_DEVICE_INFO).toList(),
        )
        assertFalse(socket.closed)
    }

    private fun legacyResponse(transactionId: Int): ByteArray {
        val payload = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(PtpResponseCode.OK.toShort())
            .putInt(transactionId)
            .array()
        return ByteBuffer.allocate(6 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(6 + payload.size)
            .putShort(3)
            .put(payload)
            .array()
    }

    private fun legacyDataPacket(transactionId: Int, payload: ByteArray): ByteArray {
        val bodySize = 2 + 4 + payload.size
        return ByteBuffer.allocate(6 + bodySize).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(6 + bodySize)
            .putShort(2)
            .putShort(PtpOpCode.GET_DEVICE_INFO.toShort())
            .putInt(transactionId)
            .put(payload)
            .array()
    }
}
