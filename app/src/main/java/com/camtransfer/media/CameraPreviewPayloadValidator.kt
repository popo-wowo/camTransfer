package com.camtransfer.media

enum class CameraPreviewPayloadKind {
    JPEG,
    HEIF,
}

object CameraPreviewPayloadValidator {
    fun kindOf(payload: ByteArray): CameraPreviewPayloadKind? = when {
        isCompleteJpeg(payload) -> CameraPreviewPayloadKind.JPEG
        isHeif(payload) -> CameraPreviewPayloadKind.HEIF
        else -> null
    }

    private fun isCompleteJpeg(payload: ByteArray): Boolean =
        payload.size >= 4 &&
            payload[0] == 0xFF.toByte() &&
            payload[1] == 0xD8.toByte() &&
            payload[payload.lastIndex - 1] == 0xFF.toByte() &&
            payload[payload.lastIndex] == 0xD9.toByte()

    private fun isHeif(payload: ByteArray): Boolean {
        if (payload.size < 16 || ascii(payload, 4) != "ftyp") return false
        val boxSize = uint32(payload, 0)
        if (boxSize < 16 || boxSize > payload.size) return false
        if (ascii(payload, 8) in HEIF_BRANDS) return true
        var offset = 16
        while (offset + 4 <= boxSize) {
            if (ascii(payload, offset) in HEIF_BRANDS) return true
            offset += 4
        }
        return false
    }

    private fun uint32(payload: ByteArray, offset: Int): Int =
        ((payload[offset].toInt() and 0xFF) shl 24) or
            ((payload[offset + 1].toInt() and 0xFF) shl 16) or
            ((payload[offset + 2].toInt() and 0xFF) shl 8) or
            (payload[offset + 3].toInt() and 0xFF)

    private fun ascii(payload: ByteArray, offset: Int): String =
        payload.copyOfRange(offset, offset + 4).toString(Charsets.US_ASCII)

    private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heis", "hevm", "heif", "mif1", "msf1")
}
