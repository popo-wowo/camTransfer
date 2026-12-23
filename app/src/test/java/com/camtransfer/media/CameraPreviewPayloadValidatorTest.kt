package com.camtransfer.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CameraPreviewPayloadValidatorTest {

    @Test
    fun acceptsOnlyCompleteJpegPayload() {
        assertEquals(
            CameraPreviewPayloadKind.JPEG,
            CameraPreviewPayloadValidator.kindOf(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte()),
            ),
        )
        assertNull(
            CameraPreviewPayloadValidator.kindOf(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2),
            ),
        )
    }

    @Test
    fun acceptsHeifFtypWithSupportedMajorOrCompatibleBrand() {
        assertEquals(
            CameraPreviewPayloadKind.HEIF,
            CameraPreviewPayloadValidator.kindOf(ftyp("heic", "mif1")),
        )
        assertEquals(
            CameraPreviewPayloadKind.HEIF,
            CameraPreviewPayloadValidator.kindOf(ftyp("isom", "heif")),
        )
    }

    @Test
    fun rejectsTruncatedOrUnrelatedPayload() {
        assertNull(CameraPreviewPayloadValidator.kindOf(byteArrayOf()))
        assertNull(CameraPreviewPayloadValidator.kindOf(byteArrayOf(0, 0, 0, 12, 'f'.code.toByte())))
        assertNull(CameraPreviewPayloadValidator.kindOf(ftyp("isom", "mp42")))
    }

    @Test
    fun missingEoiIsIncompleteAndCannotBecomeNormalLoaded() {
        val payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(64 * 1024)

        assertEquals(
            CameraEncodedValidation.Incomplete(
                CameraPreviewPayloadKind.JPEG,
                "JPEG payload is missing EOI",
            ),
            CameraPreviewPayloadValidator.validate(payload),
        )
        assertFalse(CameraPreviewPublicationPolicy.canPublishLoaded(CameraDecodedState.DegradedDecoded(payload.size)))
    }

    private fun ftyp(majorBrand: String, compatibleBrand: String): ByteArray {
        val size = 20
        return byteArrayOf(
            0, 0, 0, size.toByte(),
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        ) + majorBrand.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0, 0, 0, 0) +
            compatibleBrand.toByteArray(Charsets.US_ASCII)
    }
}
