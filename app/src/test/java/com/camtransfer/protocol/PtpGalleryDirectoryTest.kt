package com.camtransfer.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class PtpGalleryDirectoryTest {
    private fun source(connection: PtpConnection) = com.camtransfer.service.gallery.PtpCameraGallerySource(
        androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection, PtpCommands(connection),
    )

    @Test
    fun truncatedDateGroupsAreNotAnEmptyCatalog() = runBlocking {
        val connection = openCatalog(byteArrayOf(1, 0), emptyList())
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue("Expected invalid 9053, got $failure", failure is IllegalArgumentException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun incompleteGroupListCannotMasqueradeAsAnUncountedList() = runBlocking {
        val record = byteArrayOf(9) + "20260620\u0000".toByteArray(Charsets.UTF_16LE) + word(1)
        val data = word(2) + word(record.size + 4) + record
        val connection = openCatalog(data, listOf(7))
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue("Expected invalid 9053, got $failure", failure is IllegalArgumentException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun inconsistentEvidenceDoesNotLeakHandlesOrCounts() = runBlocking {
        val connection = openCatalog(groups(2), listOf(7))
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun explicitZeroStaysEmptyWithoutImplicitStartupOrStandardEnumeration() = runBlocking {
        val connection = openCatalog(word(0), emptyList())
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(0, connection.directory?.handles?.size)
        assertTrue(source(connection).fastInitialFiles().isEmpty())
    }

    @Test
    fun consecutiveCatalogQueriesKeepCameraOrderWithoutWritingAnySearchConditions() = runBlocking {
        // No 9051 replies are staged. Any filter write will desynchronize the next read.
        val connection = openCatalog(groups(2), listOf(7, 3), repeatQuery = true)
        repeat(2) {
            connection.loadCameraVendorGalleryObjectHandles()
            val files = source(connection).fastInitialFiles()
            assertEquals(listOf(7, 3), files.map { it.info.handle })
            assertTrue(files.all { it.formatHints.isEmpty() })
            assertTrue(connection.hasTransport)
        }
    }

    @Test
    fun brokenPacketDuringHandleReadCannotPublishACatalog() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), handlePacket = word(3))
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue("Expected invalid packet length, got $failure", failure is IllegalArgumentException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun disconnectedHandleReadCannotPublishACatalog() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), handlePacket = byteArrayOf())
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue(failure is java.io.EOFException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun missingDirectoryCannotTriggerAQueryFromMetadataLookup() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7))
        val failure = runCatching { source(connection).fastInitialFiles() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(listOf(7), connection.directory?.handles)
    }

    @Test
    fun handleReadCannotHideLostSessionOrInvalidTransaction() = runBlocking {
        for (code in listOf(PtpResponseCode.SESSION_NOT_OPEN, PtpResponseCode.INVALID_TRANSACTION_ID)) {
            val connection = openCatalog(groups(1), listOf(7), handleResponse = code)
            val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("0x${code.toString(16)}"))
            assertEquals(null, connection.directory)
        }
    }

    @Test
    fun cancellationDuringHandleReadEscapesInsteadOfPublishing() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), handlePacket = byteArrayOf(), cancelAtEnd = true)
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(null, connection.directory)
    }

    private suspend fun openCatalog(
        dates: ByteArray,
        handles: List<Int>,
        repeatQuery: Boolean = false,
        handlePacket: ByteArray? = null,
        handleResponse: Int = PtpResponseCode.OK,
        cancelAtEnd: Boolean = false,
    ): PtpConnection {
        val stream = ByteArrayOutputStream()
        var tid = 0
        fun reply(opcode: Int, data: ByteArray? = null, response: Int = PtpResponseCode.OK) {
            tid++
            if (data != null) {
                stream.write(word(12 + data.size) + word(2 or (opcode shl 16)) + word(tid) + data)
            }
            stream.write(word(12) + word(3 or (response shl 16)) + word(tid))
        }
        fun property(data: ByteArray) = reply(PtpOpCode.GET_DEVICE_PROP_VALUE, data)
        repeat(if (repeatQuery) 2 else 1) {
            repeat(2) { property(word(0)) }
            repeat(2) { reply(PtpOpCode.SET_DEVICE_PROP_VALUE) }
            reply(PtpOpCode.CAMERA_VENDOR_GET_SEARCH_MODE_DESC_ALL, word(0))
            reply(PtpOpCode.CAMERA_VENDOR_GET_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE, dates)
            property(word(0))
            property(word(handles.size))
            if (handlePacket != null) stream.write(handlePacket)
            else reply(
                PtpOpCode.GET_DEVICE_PROP_VALUE,
                handles.fold(word(handles.size)) { bytes, handle -> bytes + word(handle) },
                handleResponse,
            )
        }
        val socket = FakeSocket(object : ByteArrayInputStream(stream.toByteArray()) {
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (cancelAtEnd && available() == 0) throw CancellationException("catalog cancelled")
                return super.read(bytes, off, len)
            }
        })
        return PtpConnection().apply { openTransportOnce(socketFactory = QueueSocketFactory(socket)) }
    }

    private fun groups(count: Int) =
        if (count == 0) word(0) else word(1) + "20260620".toByteArray() + word(count)

    private fun word(value: Int) =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
