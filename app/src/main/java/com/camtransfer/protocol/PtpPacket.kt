package com.camtransfer.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

// Client memory budgets, not camera capabilities. Each partial-object request
// (currently 4 MiB) owns its own data budget, independent of original file size.
internal object PtpReadLimits {
    const val CONTROL_PACKET_BYTES = 64 * 1024
    const val TRANSACTION_DATA_BYTES = 8 * 1024 * 1024
    const val LEGACY_PACKET_BYTES = TRANSACTION_DATA_BYTES + 12
    const val TRANSACTION_PACKETS = 8192
}

data class PtpPacket(
    val type: Int,
    val payload: ByteArray,
    val transactionId: Int? = null,
) {

    val totalLength: Int get() = 8 + payload.size

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(8 + payload.size)
        buf.putInt(type)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        fun decode(raw: ByteArray): PtpPacket {
            if (raw.size < 8) throw IllegalArgumentException("Packet too short: ${raw.size} bytes")
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val length = buf.getInt()
            val type = buf.getInt()
            require(length in 8..raw.size && length - 8 <= PtpReadLimits.TRANSACTION_DATA_BYTES) {
                "Invalid PTP packet length: $length"
            }
            val payload = raw.copyOfRange(8, length)
            return PtpPacket(type, payload)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PtpPacket) return false
        return type == other.type && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * type + payload.contentHashCode()
}

object PtpPacketBuilder {

    fun buildInitCommandRequest(guid: ByteArray, friendlyName: String): ByteArray {
        val nameUtf16 = encodeUtf16LE(friendlyName)
        val payloadSize = 16 + nameUtf16.size + 4
        val payload = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN)
        payload.put(guid, 0, 16)
        payload.put(nameUtf16)
        payload.putInt(CameraVendorConst.STANDARD_PTP_IP_PROTOCOL_VERSION)
        return PtpPacket(PtpPacketType.INIT_COMMAND_REQUEST, payload.array()).encode()
    }

    fun buildCameraVendorLegacyInitCommandRequest(
        friendlyName: String,
        clientIp: String? = null,
    ): ByteArray {
        val payload = ByteBuffer
            .allocate(4 + 4 + 16 + CameraVendorConst.INIT_DEVICE_NAME_BYTE_COUNT)
            .order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(PtpPacketType.INIT_COMMAND_REQUEST)
        payload.putInt(CameraVendorConst.CAMERA_VENDOR_LEGACY_PROTOCOL_VERSION.toInt())
        CameraVendorConst.INIT_GUID_BASE_WORDS.forEach { payload.putInt(it.toInt()) }
        payload.putInt(cameraWifiIpWord(clientIp).toInt())
        payload.put(rawUtf16LE(friendlyName, CameraVendorConst.INIT_DEVICE_NAME_BYTE_COUNT))

        return ByteBuffer.allocate(4 + payload.position())
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4 + payload.position())
            .put(payload.array())
            .array()
    }

    fun buildInitEventRequest(connectionNumber: Int): ByteArray {
        val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(connectionNumber)
        return PtpPacket(PtpPacketType.INIT_EVENT_REQUEST, payload.array()).encode()
    }

    fun buildOperationRequest(opCode: Int, transactionId: Int, params: List<Int> = emptyList()): ByteArray {
        val payloadSize = 4 + 2 + 4 + params.size * 4
        val payload = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(1) // dataPhaseInfo: 1 = no data
        payload.putShort(opCode.toShort())
        payload.putInt(transactionId)
        for (p in params) payload.putInt(p)
        return PtpPacket(PtpPacketType.OPERATION_REQUEST, payload.array()).encode()
    }

    fun buildOperationRequest(
        opCode: Int,
        transactionId: Int,
        params: List<Int> = emptyList(),
        dataPhase: Int,
    ): ByteArray {
        val payloadSize = 4 + 2 + 4 + params.size * 4
        val payload = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(dataPhase)
        payload.putShort(opCode.toShort())
        payload.putInt(transactionId)
        for (p in params) payload.putInt(p)
        return PtpPacket(PtpPacketType.OPERATION_REQUEST, payload.array()).encode()
    }

    fun buildCameraVendorLegacyOperationRequest(
        opCode: Int,
        transactionId: Int,
        params: List<Int> = emptyList(),
        dataPhase: Int = 1,
    ): ByteArray {
        val length = 4 + 2 + 2 + 4 + params.size * 4
        val data = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        data.putInt(length)
        data.putShort(dataPhase.toShort())
        data.putShort(opCode.toShort())
        data.putInt(transactionId)
        params.forEach { data.putInt(it) }
        return data.array()
    }

    fun buildCameraVendorLegacyDataOutRequest(
        opCode: Int,
        transactionId: Int,
        data: ByteArray,
    ): ByteArray {
        val length = 4 + 2 + 2 + 4 + data.size
        val packet = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(length)
        packet.putShort(2)
        packet.putShort(opCode.toShort())
        packet.putInt(transactionId)
        packet.put(data)
        return packet.array()
    }

    fun buildEndDataPacket(transactionId: Int, data: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(4 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(transactionId)
        payload.put(data)
        return PtpPacket(PtpPacketType.END_DATA_PACKET, payload.array()).encode()
    }

    fun encodeUtf16LE(str: String): ByteArray {
        val chars = str.toCharArray()
        val buf = ByteBuffer.allocate((chars.size + 1) * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (c in chars) buf.putShort(c.code.toShort())
        buf.putShort(0) // null terminator
        return buf.array()
    }

    private fun rawUtf16LE(str: String, paddedTo: Int): ByteArray {
        val raw = str.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)
        return when {
            raw.size == paddedTo -> raw
            raw.size > paddedTo -> raw.copyOf(paddedTo)
            else -> raw + ByteArray(paddedTo - raw.size)
        }
    }

    private fun cameraWifiIpWord(clientIp: String?): Long {
        val parts = clientIp?.split(".")?.mapNotNull { it.toIntOrNull() } ?: return 0
        if (parts.size != 4 || parts.any { it !in 0..255 }) return 0
        if (parts[0] != 192 || parts[1] != 168 || parts[2] != 0) return 0
        return ((parts[0].toLong() and 0xFF) shl 24) or
            ((parts[1].toLong() and 0xFF) shl 16) or
            ((parts[2].toLong() and 0xFF) shl 8) or
            (parts[3].toLong() and 0xFF)
    }
}

object CameraVendorLegacyPacketDecoder {
    fun decode(raw: ByteArray, packetLength: Int? = null, expectedOpCode: Int? = null): PtpPacket {
        require(raw.size >= 6) { "Legacy packet too short: ${raw.size} bytes" }
        val length = packetLength ?: ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        require(length in 6..PtpReadLimits.LEGACY_PACKET_BYTES && raw.size >= length) {
            "Invalid legacy packet length: $length"
        }
        val kind = ByteBuffer.wrap(raw, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        if (kind == 2 || kind == 21) {
            require(length >= 12) { "Legacy data packet too short: $length bytes" }
            // Kind 2 has an operation code at offset 6. Kind 21's prefix is opaque.
            if (kind == 2 && expectedOpCode != null) {
                val actual = ByteBuffer.wrap(raw, 6, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                require(actual == expectedOpCode) {
                    "Legacy data opcode mismatch: expected=$expectedOpCode actual=$actual"
                }
            }
            return PtpPacket(PtpPacketType.DATA_PACKET, raw.copyOfRange(12, length), transactionId = leInt(raw, 8))
        }
        require(length <= PtpReadLimits.CONTROL_PACKET_BYTES) { "Oversized legacy control packet: $length" }
        val body = raw.copyOfRange(6, length)
        return when (kind) {
            3 -> PtpPacket(
                PtpPacketType.OPERATION_RESPONSE,
                body,
                transactionId = body.takeIf { it.size >= 6 }?.let { leInt(it, 2) },
            )
            12 -> PtpPacket(
                PtpPacketType.OPERATION_RESPONSE,
                byteArrayOf(0x01, 0x20) + (if (body.size >= 6) body.copyOfRange(2, 6) else byteArrayOf()),
                transactionId = body.takeIf { it.size >= 6 }?.let { leInt(it, 2) },
            )
            else -> PtpPacket(kind, body)
        }
    }

    private fun leInt(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}

internal object CameraVendorLegacyPacketNormalizer {
    fun additionalTailBytesForDataPayload(opCode: Int, packetIndex: Int, payload: ByteArray): Int {
        if (opCode != PtpOpCode.CAMERA_VENDOR_GET_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE) return 0
        if (packetIndex != 0) return 0
        if (payload.size < 20) return 0

        val nestedLength = uint32(payload, 4)
        val nestedKind = uint16(payload, 8)
        val nestedOpCode = uint16(payload, 10)
        val firstCount = uint32(payload, 0)
        val secondCount = uint32(payload, 16)
        if (
            nestedLength == payload.size + 12 &&
            nestedKind == 2 &&
            nestedOpCode == opCode &&
            firstCount == secondCount
        ) {
            return 4 + nestedLength - payload.size
        }
        return 0
    }

    fun normalizeDataPayload(
        opCode: Int,
        packetIndex: Int,
        payload: ByteArray,
        expectedTransactionId: Int? = null,
    ): ByteArray {
        if (opCode != PtpOpCode.CAMERA_VENDOR_GET_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE) return payload
        if (packetIndex != 0) return payload
        if (payload.size < 20) return payload

        val nestedLength = uint32(payload, 4)
        val nestedKind = uint16(payload, 8)
        val nestedOpCode = uint16(payload, 10)
        val firstCount = uint32(payload, 0)
        val secondCount = uint32(payload, 16)
        if (expectedTransactionId != null && nestedKind == 2 && nestedOpCode == opCode &&
            firstCount == secondCount && (nestedLength == payload.size - 4 || nestedLength > payload.size)
        ) {
            val innerId = uint32(payload, 12)
            if (innerId != expectedTransactionId) {
                throw PtpTransactionMismatchException(expectedTransactionId, innerId, opCode)
            }
        }
        if (
            nestedLength == payload.size - 4 &&
            nestedKind == 2 &&
            nestedOpCode == opCode &&
            firstCount == secondCount
        ) {
            return CameraVendorLegacyPacketDecoder.decode(
                raw = payload.copyOfRange(4, payload.size),
                packetLength = nestedLength,
            ).payload
        }
        if (payload.size >= 12) {
            val duplicatedCount = uint32(payload, 4)
            val firstRecordLength = uint32(payload, 8)
            if (firstCount == duplicatedCount && firstRecordLength in 6..128) {
                return payload.copyOfRange(4, payload.size)
            }
        }
        if (
            nestedLength == payload.size + 12 &&
            nestedKind == 2 &&
            nestedOpCode == opCode &&
            firstCount == secondCount
        ) {
            return payload.copyOfRange(16, payload.size)
        }
        if (
            nestedLength > payload.size &&
            nestedKind == 2 &&
            nestedOpCode == opCode &&
            firstCount == secondCount
        ) {
            return payload.copyOfRange(16, payload.size)
        }
        return payload
    }

    private fun uint16(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    private fun uint32(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
