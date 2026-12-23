package com.camtransfer.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class PtpConnectionInitFallbackTest {
    @Test
    fun oneAttemptPrimitivesKeepTransportInitAndOpenSessionSeparate() = runBlocking {
        val socket = FakeSocket(ByteArrayInputStream(initAck() + openSessionOk()))
        val factory = QueueSocketFactory(socket)
        val connection = PtpConnection()

        val transport = connection.openTransportOnce(
            host = CameraVendorConst.DEFAULT_CAMERA_IP,
            socketFactory = factory,
            connectTimeoutMs = 1_500,
            initReadTimeoutMs = 15_000,
        )

        assertEquals(1, factory.createdSockets)
        assertEquals(0, socket.output.size())
        assertEquals("192.168.0.138", transport.socketLocalIp)

        val init = connection.initializePtpOnce(
            variant = CameraVendorPtpInitPolicy.legacyInitVariants().first(),
            clientName = "CamTransfer",
            commandReadTimeoutMs = 15_000,
        )

        assertEquals("CameraVendor legacy + client IP GUID", init.variant.label)
        assertEquals(42, init.connectionNumber)
        assertArrayEquals(
            byteArrayOf(138.toByte(), 0x00, 168.toByte(), 192.toByte()),
            socket.output.toByteArray().copyOfRange(24, 28),
        )
        val bytesAfterInit = socket.output.size()

        val opened = connection.openSessionOnce(sessionNumber = 7)
        assertEquals(42, init.connectionNumber)
        assertEquals(7, opened.sessionNumber)
        assertEquals(1, opened.response.transactionId)
        assertEquals(bytesAfterInit + 16, socket.output.size())
        val request = java.nio.ByteBuffer.wrap(socket.output.toByteArray())
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, request.getInt(bytesAfterInit + 8))
        assertEquals(7, request.getInt(bytesAfterInit + 12))
    }

    @Test
    fun initializePtpOnceRejectsInvalidAckWithoutTryingAnotherVariant() = runBlocking {
        val socket = FakeSocket(ByteArrayInputStream(invalidInitAck()))
        val factory = QueueSocketFactory(socket)
        val connection = PtpConnection()
        connection.openTransportOnce(
            socketFactory = factory,
            connectTimeoutMs = 1_500,
            initReadTimeoutMs = 15_000,
        )

        val failure = runCatching {
            connection.initializePtpOnce(
                variant = CameraVendorPtpInitPolicy.legacyInitVariants().first(),
                clientName = "CamTransfer",
                commandReadTimeoutMs = 15_000,
            )
        }.exceptionOrNull()

        assertEquals(1, factory.createdSockets)
        assertEquals(true, failure is PtpInitRejectedException)
        assertEquals(true, failure?.message.orEmpty().contains("packetType=0x3"))
    }

    @Test
    fun connectUsesClientIpInitBeforePlainLegacyFallback() = runBlocking {
        val socket = FakeSocket(ByteArrayInputStream(initAck() + openSessionOk()))
        val factory = QueueSocketFactory(socket)

        PtpConnection().connect(
            host = CameraVendorConst.DEFAULT_CAMERA_IP,
            socketFactory = factory,
            connectTimeoutMs = 10,
            initReadTimeoutMs = 10,
            commandReadTimeoutMs = 10,
            confirmGalleryMode = false,
        )

        assertEquals(1, factory.createdSockets)
        assertArrayEquals(
            byteArrayOf(138.toByte(), 0x00, 168.toByte(), 192.toByte()),
            socket.output.toByteArray().copyOfRange(24, 28),
        )
    }

    @Test
    fun connectFallsBackToPlainLegacyWhenClientIpInitFails() = runBlocking {
        val clientIpSocket = FakeSocket(ByteArrayInputStream(ByteArray(0)), localAddress = "192.168.0.138")
        val plainSocket = FakeSocket(ByteArrayInputStream(initAck() + openSessionOk()), localAddress = "192.168.0.138")
        val factory = QueueSocketFactory(clientIpSocket, plainSocket)

        PtpConnection().connect(
            host = CameraVendorConst.DEFAULT_CAMERA_IP,
            socketFactory = factory,
            connectTimeoutMs = 10,
            initReadTimeoutMs = 10,
            commandReadTimeoutMs = 10,
            confirmGalleryMode = false,
        )

        assertEquals(2, factory.createdSockets)
        assertArrayEquals(
            byteArrayOf(138.toByte(), 0x00, 168.toByte(), 192.toByte()),
            clientIpSocket.output.toByteArray().copyOfRange(24, 28),
        )
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x00),
            plainSocket.output.toByteArray().copyOfRange(24, 28),
        )
    }

    private fun initAck(): ByteArray =
        byteArrayOf(
            0x0C, 0x00, 0x00, 0x00,
            0x02, 0x00, 0x00, 0x00,
            0x2A, 0x00, 0x00, 0x00,
        )

    private fun invalidInitAck(): ByteArray =
        byteArrayOf(
            0x0C, 0x00, 0x00, 0x00,
            0x03, 0x00, 0x00, 0x00,
            0x2A, 0x00, 0x00, 0x00,
        )

    private fun openSessionOk(): ByteArray =
        byteArrayOf(
            0x0C, 0x00, 0x00, 0x00,
            0x03, 0x00,
            0x01, 0x20,
            0x01, 0x00, 0x00, 0x00,
        )
}
