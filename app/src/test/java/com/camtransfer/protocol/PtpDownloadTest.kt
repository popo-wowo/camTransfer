package com.camtransfer.protocol

import com.camtransfer.model.TransferDownloadMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpDownloadTest {
    private val jpeg = byteArrayOf(-1, -40, 1, 2, -1, -39)

    @Test
    fun rejectedOrInvalidFreshInfoNeverFallsBackToCatalogLength() = runBlocking {
        for (info in listOf(null, info(0), info(-1), info(jpeg.size).copyOf(12))) {
            val session = session(info, listOf(jpeg))
            val sink = ByteArrayOutputStream()
            val error = runCatching { session.writeObjectToStream(9, jpeg.size, output = sink) }.exceptionOrNull()
            assertTrue("fresh info invalid but got $error", error != null)
            assertEquals(0, sink.size())
        }
    }

    @Test
    fun compressedTransferUsesNewLengthAndHandlesSplitEoi() = runBlocking {
        val session = session(info(jpeg.size), listOf(jpeg.dropLast(1).toByteArray(), byteArrayOf(-39)), compressed = true)
        assertArrayEquals(jpeg, session.getObject(9, 1234, TransferDownloadMode.COMPRESSED))
    }

    @Test
    fun emptyShortOverlongAndSameLengthBrokenJpegNeverSucceed() = runBlocking {
        for (chunks in listOf(
            listOf(byteArrayOf()), listOf(jpeg.copyOf(3), byteArrayOf()), listOf(jpeg + 0),
            listOf(jpeg.copyOf().apply { this[5] = 0 }), listOf(ByteArray(jpeg.size)),
        )) {
            val session = session(info(jpeg.size), chunks)
            val result = runCatching { session.getObject(9, jpeg.size) }
            assertTrue("unexpected success on ${chunks.map { it.size }}", result.isFailure)
        }
    }

    @Test
    fun originalIsNotReducedToItsEmbeddedJpeg() = runBlocking {
        val raf = "FUJIFILMCCD-RAW ".toByteArray() + jpeg + word(0)
        val session = session(info(raf.size, PtpObjectFormat.CAMERA_VENDOR_RAF), listOf(raf))
        assertArrayEquals(raf, session.getObject(9))
    }

    @Test
    fun cancellationIsNotRetriedWithSmallerRequest() = runBlocking {
        var interruptions = 0
        var resetRead = false
        val session = session(info(jpeg.size), emptyList(), reset = { resetRead = true }, interrupted = {
            interruptions++
            throw CancellationException("interrupted")
        })
        val error = runCatching { session.getObject(9) }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(1, interruptions)
        // An exception during the packet read leaves the stream unsynchronized.
        assertEquals(false, resetRead)
    }

    @Test
    fun cancellationBetweenPacketsResetsTheAcceptedMode() = runBlocking {
        var resetRead = false
        val session = session(info(jpeg.size), listOf(jpeg), reset = { resetRead = true })
        val sink = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray) { throw CancellationException("sink stopped") }
        }
        val error = runCatching { session.writeObjectToStream(9, output = sink) }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(resetRead)
    }

    private suspend fun session(
        info: ByteArray?,
        chunks: List<ByteArray>,
        compressed: Boolean = false,
        interrupted: (() -> Unit)? = null,
        reset: () -> Unit = {},
    ): PtpCommands {
        val stream = ByteArrayOutputStream()
        var tid = 0
        fun reply(opcode: Int, data: ByteArray? = null, status: Int = PtpResponseCode.OK) {
            tid++
            if (data != null) stream.write(word(data.size + 12) + word(2 or (opcode shl 16)) + word(tid) + data)
            stream.write(word(12) + word(3 or (status shl 16)) + word(tid))
        }
        repeat(2) { reply(PtpOpCode.GET_DEVICE_PROP_VALUE, word(0)) }
        repeat(if (compressed) 2 else 1) { reply(PtpOpCode.SET_DEVICE_PROP_VALUE) }
        reply(PtpOpCode.GET_OBJECT_INFO, info, if (info == null) PtpResponseCode.OPERATION_NOT_SUPPORTED else PtpResponseCode.OK)
        chunks.forEach { reply(PtpOpCode.GET_PARTIAL_OBJECT, it) }
        val beforeReset = stream.size()
        if (interrupted != null) tid++ // interrupted partial read consumed its TID
        reply(PtpOpCode.SET_DEVICE_PROP_VALUE)
        val socket = FakeSocket(object : ByteArrayInputStream(stream.toByteArray()) {
            private var didInterrupt = false
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (pos == beforeReset) {
                    if (interrupted != null && !didInterrupt) {
                        didInterrupt = true
                        interrupted()
                    }
                    reset()
                }
                return super.read(bytes, off, len)
            }
        })
        return PtpCommands(PtpConnection().apply { openTransportOnce(socketFactory = QueueSocketFactory(socket)) })
    }

    private fun info(size: Int, format: Int = PtpObjectFormat.JPEG) =
        word(1) + word(format) + word(size) + ByteArray(44)

    private fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
