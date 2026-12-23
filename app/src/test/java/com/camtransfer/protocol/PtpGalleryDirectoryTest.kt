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
    fun longerUnrelatedFormatQueryCannotReplaceBaseCatalog() = runBlocking {
        val connection = openCatalog(groups(2), listOf(7, 3), listOf(9, 7, 5))
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(listOf(7, 3), connection.directory?.handles)
    }

    @Test
    fun completeSupersetRetainsCameraOrder() = runBlocking {
        val connection = openCatalog(groups(2), listOf(7, 3), listOf(3, 9, 7))
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(listOf(3, 9, 7), connection.directory?.handles)
        assertEquals(3, connection.directory?.handles?.size)
        repeat(2) {
            assertEquals(listOf(3, 9, 7), source(connection).fastInitialFiles().map { it.info.handle })
            assertTrue(connection.hasTransport)
        }
    }

    @Test
    fun brokenPacketDuringOptionalProbeCannotPublishACatalog() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), probePacket = word(3))
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue("Expected invalid packet length, got $failure", failure is IllegalArgumentException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun disconnectedOptionalProbeCannotPublishACatalog() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), probePacket = byteArrayOf())
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue(failure is java.io.EOFException)
        assertEquals(null, connection.directory)
    }

    @Test
    fun invalidOptionalEvidenceDoesNotReplaceOrAnnotateTheBase() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), listOf(7, 8), extensionGroups = groups(1))
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(listOf(7), connection.directory?.handles)
        assertTrue(CameraVendorSearchMode.FORMAT_HEIF !in requireNotNull(connection.directory).byFormat)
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
    fun optionalProbeCannotHideLostSessionOrInvalidTransaction() = runBlocking {
        for (code in listOf(PtpResponseCode.SESSION_NOT_OPEN, PtpResponseCode.INVALID_TRANSACTION_ID)) {
            val connection = openCatalog(groups(1), listOf(7), probeResponse = code)
            val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("0x${code.toString(16)}"))
            assertEquals(null, connection.directory)
        }
    }

    @Test
    fun unsupportedFormatQueriesDoNotBlockBaseCatalog() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), probeResponse = PtpResponseCode.OPERATION_NOT_SUPPORTED)
        connection.loadCameraVendorGalleryObjectHandles()
        assertEquals(listOf(7), connection.directory?.handles)
    }

    @Test
    fun cancellationDuringOptionalProbeEscapesInsteadOfPublishing() = runBlocking {
        val connection = openCatalog(groups(1), listOf(7), probePacket = byteArrayOf(), cancelAtEnd = true)
        val failure = runCatching { connection.loadCameraVendorGalleryObjectHandles() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(null, connection.directory)
    }

    private suspend fun openCatalog(
        dates: ByteArray,
        handles: List<Int>,
        extension: List<Int> = emptyList(),
        extensionGroups: ByteArray = groups(extension.size),
        probePacket: ByteArray? = null,
        probeResponse: Int = PtpResponseCode.OK,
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
        fun directory(datesPayload: ByteArray, items: List<Int>, initial: Boolean) {
            reply(PtpOpCode.CAMERA_VENDOR_GET_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE, datesPayload)
            if (initial) property(word(0))
            property(word(items.size))
            property(items.fold(word(items.size)) { bytes, handle -> bytes + word(handle) })
        }

        repeat(2) { property(word(0)) }
        repeat(2) { reply(PtpOpCode.SET_DEVICE_PROP_VALUE) }
        reply(PtpOpCode.CAMERA_VENDOR_GET_SEARCH_MODE_DESC_ALL, word(0))
        directory(dates, handles, initial = true)
        if (probePacket != null) {
            stream.write(probePacket)
        } else {
            for (mask in CameraVendorOfficialGalleryStartupPolicy.formatHintMasks()) {
                reply(PtpOpCode.CAMERA_VENDOR_SET_SEARCH_MODE_ALL, response = probeResponse)
                if (probeResponse != PtpResponseCode.OK) continue
                val items = if (mask == CameraVendorSearchMode.FORMAT_HEIF) extension else emptyList()
                val evidence = if (mask == CameraVendorSearchMode.FORMAT_HEIF) extensionGroups else groups(0)
                directory(evidence, items, initial = false)
            }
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
