package com.camtransfer.media

enum class CameraPreviewPayloadKind {
    JPEG,
    HEIF,
}

sealed interface CameraEncodedValidation {
    data class Complete(val kind: CameraPreviewPayloadKind) : CameraEncodedValidation
    data class Incomplete(
        val kind: CameraPreviewPayloadKind?,
        val reason: String,
    ) : CameraEncodedValidation
    data class Unsupported(val reason: String) : CameraEncodedValidation
}

enum class CameraPreviewVariant {
    THUMBNAIL,
    HIGH_DEFINITION,
}

enum class CameraDecodeFailureKind {
    ENCODED_INCOMPLETE,
    ENCODED_UNSUPPORTED,
    DECODER_RETURNED_NULL,
    DECODE_EXCEPTION,
    OUT_OF_MEMORY,
    STALE_PUBLICATION,
}

enum class CameraMediaFailureDisposition {
    RETRYABLE,
    ITEM,
    TERMINAL,
}

sealed interface CameraDecodedState<out T> {
    data class DecodedReady<T>(val value: T) : CameraDecodedState<T>
    data class Failed(
        val kind: CameraDecodeFailureKind,
        val message: String,
        val cause: Throwable? = null,
    ) : CameraDecodedState<Nothing>
    data class DegradedDecoded(val encodedSize: Int) : CameraDecodedState<Nothing>
}

object CameraPreviewPublicationPolicy {
    fun canPublishLoaded(state: CameraDecodedState<*>): Boolean =
        state is CameraDecodedState.DecodedReady
}

object CameraPreviewPayloadValidator {
    fun validate(payload: ByteArray): CameraEncodedValidation = when {
        isCompleteJpeg(payload) -> CameraEncodedValidation.Complete(CameraPreviewPayloadKind.JPEG)
        isJpegStart(payload) -> CameraEncodedValidation.Incomplete(
            CameraPreviewPayloadKind.JPEG,
            "JPEG payload is missing EOI",
        )
        isHeif(payload) -> CameraEncodedValidation.Complete(CameraPreviewPayloadKind.HEIF)
        looksLikeFtyp(payload) -> CameraEncodedValidation.Incomplete(
            CameraPreviewPayloadKind.HEIF,
            "HEIF ftyp box is truncated or unsupported",
        )
        else -> CameraEncodedValidation.Unsupported("payload is not a supported preview image")
    }

    fun kindOf(payload: ByteArray): CameraPreviewPayloadKind? =
        (validate(payload) as? CameraEncodedValidation.Complete)?.kind

    private fun isCompleteJpeg(payload: ByteArray): Boolean =
        isJpegStart(payload) &&
            payload[payload.lastIndex - 1] == 0xFF.toByte() &&
            payload[payload.lastIndex] == 0xD9.toByte()

    private fun isJpegStart(payload: ByteArray): Boolean =
        payload.size >= 2 && payload[0] == 0xFF.toByte() && payload[1] == 0xD8.toByte()

    private fun looksLikeFtyp(payload: ByteArray): Boolean =
        payload.size >= 8 && ascii(payload, 4) == "ftyp"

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
