package com.camtransfer.protocol

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

internal class QueueSocketFactory(private vararg val sockets: FakeSocket) : SocketFactory() {
    var createdSockets: Int = 0
        private set

    override fun createSocket(): Socket = sockets[createdSockets++]
    override fun createSocket(host: String?, port: Int): Socket = createSocket()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket()

    override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket()
}

internal class FakeSocket(
    private val input: InputStream,
    private val localAddress: String = "192.168.0.138",
) : Socket() {
    val output = ByteArrayOutputStream()
    var closed: Boolean = false
        private set

    override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): ByteArrayOutputStream = output
    override fun getLocalAddress(): InetAddress = InetAddress.getByName(localAddress)
    override fun close() {
        closed = true
    }

    override fun setTcpNoDelay(on: Boolean) = Unit
    override fun setReceiveBufferSize(size: Int) = Unit
    override fun setSendBufferSize(size: Int) = Unit
    override fun getSoTimeout(): Int = 15_000
    override fun setSoTimeout(timeout: Int) = Unit
}
