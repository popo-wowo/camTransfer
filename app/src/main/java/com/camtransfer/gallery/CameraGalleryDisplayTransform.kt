package com.camtransfer.gallery

import android.graphics.Bitmap
import android.graphics.Matrix
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraPreviewVariant
import java.nio.ByteOrder
import kotlin.math.max

object CameraGalleryDisplayRotationPolicy {
    fun autoRotationDegrees(
        metadata: CameraMediaDisplayMetadata,
        decodedWidth: Int,
        decodedHeight: Int,
        encoded: ByteArray?,
    ): Int {
        exifRotationDegrees(encoded)?.let { degrees ->
            return if (rotationAlreadyApplied(degrees, decodedWidth, decodedHeight)) 0 else degrees
        }
        vendorOrientationRotationDegrees(metadata.orientation)?.let { degrees ->
            return if (rotationAlreadyApplied(degrees, decodedWidth, decodedHeight)) 0 else degrees
        }
        if (decodedWidth <= 0 || decodedHeight <= 0) return 0
        val expectedWidth = firstPositive(metadata.imagePixelWidth, metadata.thumbnailPixelWidth)
        val expectedHeight = firstPositive(metadata.imagePixelHeight, metadata.thumbnailPixelHeight)
        if (expectedWidth <= 0 || expectedHeight <= 0) return 0
        return if ((expectedHeight > expectedWidth) != (decodedHeight > decodedWidth)) 90 else 0
    }

    fun exifRotationDegrees(data: ByteArray?): Int? {
        if (data == null || data.size < 12) return null
        if (data[0].unsigned() != 0xFF || data[1].unsigned() != 0xD8) return null
        var offset = 2
        while (offset + 4 <= data.size) {
            if (data[offset].unsigned() != 0xFF) return null
            val marker = data[offset + 1].unsigned()
            if (marker == 0xDA || marker == 0xD9) return null
            val segmentLength = data.uint16BE(offset + 2)
            if (segmentLength < 2) return null
            val segmentStart = offset + 4
            val segmentEnd = offset + 2 + segmentLength
            if (segmentEnd > data.size) return null
            if (marker == 0xE1 && data.hasExifHeader(segmentStart)) {
                return tiffOrientation(data, segmentStart + EXIF_HEADER.size, segmentEnd)
                    ?.let(::rotationForExifOrientation)
            }
            offset = segmentEnd
        }
        return null
    }

    fun vendorOrientationRotationDegrees(orientation: Int?): Int? = when (orientation) {
        2 -> 90
        3 -> 180
        4 -> 270
        else -> null
    }

    private fun rotationAlreadyApplied(degrees: Int, width: Int, height: Int): Boolean =
        width > 0 && height > 0 && (degrees == 90 || degrees == 270) && height > width

    private fun firstPositive(first: Int, second: Int): Int = if (first > 0) first else second

    private fun tiffOrientation(data: ByteArray, tiffStart: Int, end: Int): Int? {
        if (tiffStart + 8 > end) return null
        val byteOrder = when {
            data[tiffStart].toInt().toChar() == 'I' && data[tiffStart + 1].toInt().toChar() == 'I' ->
                ByteOrder.LITTLE_ENDIAN
            data[tiffStart].toInt().toChar() == 'M' && data[tiffStart + 1].toInt().toChar() == 'M' ->
                ByteOrder.BIG_ENDIAN
            else -> return null
        }
        if (data.uint16(tiffStart + 2, byteOrder) != 42) return null
        val ifdOffset = data.uint32(tiffStart + 4, byteOrder)
        val ifdStart = tiffStart + ifdOffset
        if (ifdOffset < 8 || ifdStart + 2 > end) return null
        val entryCount = data.uint16(ifdStart, byteOrder)
        var entryOffset = ifdStart + 2
        repeat(entryCount) {
            if (entryOffset + 12 > end) return null
            val tag = data.uint16(entryOffset, byteOrder)
            val type = data.uint16(entryOffset + 2, byteOrder)
            val count = data.uint32(entryOffset + 4, byteOrder)
            if (tag == ORIENTATION_TAG && type == SHORT_TYPE && count == 1) {
                return data.uint16(entryOffset + 8, byteOrder)
            }
            entryOffset += 12
        }
        return null
    }

    private fun rotationForExifOrientation(orientation: Int): Int? = when (orientation) {
        3, 4 -> 180
        5, 6 -> 90
        7, 8 -> 270
        else -> null
    }

    private fun ByteArray.hasExifHeader(offset: Int): Boolean =
        offset + EXIF_HEADER.size <= size && EXIF_HEADER.indices.all { this[offset + it] == EXIF_HEADER[it] }

    private fun ByteArray.uint16BE(offset: Int): Int =
        (this[offset].unsigned() shl 8) or this[offset + 1].unsigned()

    private fun ByteArray.uint16(offset: Int, byteOrder: ByteOrder): Int =
        if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
            this[offset].unsigned() or (this[offset + 1].unsigned() shl 8)
        } else {
            (this[offset].unsigned() shl 8) or this[offset + 1].unsigned()
        }

    private fun ByteArray.uint32(offset: Int, byteOrder: ByteOrder): Int {
        val value = if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
            this[offset].unsigned() or
                (this[offset + 1].unsigned() shl 8) or
                (this[offset + 2].unsigned() shl 16) or
                (this[offset + 3].unsigned() shl 24)
        } else {
            (this[offset].unsigned() shl 24) or
                (this[offset + 1].unsigned() shl 16) or
                (this[offset + 2].unsigned() shl 8) or
                this[offset + 3].unsigned()
        }
        return value.takeIf { it >= 0 } ?: Int.MAX_VALUE
    }

    private fun Byte.unsigned(): Int = toInt() and 0xFF

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)
    private const val ORIENTATION_TAG = 0x0112
    private const val SHORT_TYPE = 3
}

object CameraGalleryBitmapDisplayTransformer {
    fun transform(
        bitmap: Bitmap,
        metadata: CameraMediaDisplayMetadata,
        variant: CameraPreviewVariant,
        encoded: ByteArray,
    ): Bitmap {
        val degrees = CameraGalleryDisplayRotationPolicy.autoRotationDegrees(
            metadata = metadata,
            decodedWidth = bitmap.width,
            decodedHeight = bitmap.height,
            encoded = encoded,
        )
        val oriented = rotate(bitmap, degrees)
        return when (variant) {
            CameraPreviewVariant.THUMBNAIL -> CameraGalleryThumbnailLetterboxCropper.crop(oriented)
            CameraPreviewVariant.HIGH_DEFINITION -> oriented
        }
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return bitmap
        val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}

internal object CameraGalleryThumbnailLetterboxCropper {
    fun crop(bitmap: Bitmap): Bitmap {
        if (bitmap.width < MIN_DIMENSION || bitmap.height < MIN_DIMENSION) return bitmap
        val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return bitmap
        } else {
            bitmap
        }
        val top = darkHorizontalBand(readable, true)
        val bottom = darkHorizontalBand(readable, false)
        val left = darkVerticalBand(readable, true)
        val right = darkVerticalBand(readable, false)
        val cropTop = top.takeIf { it >= max(2, readable.height / 80) } ?: 0
        val cropBottom = bottom.takeIf { it >= max(2, readable.height / 80) } ?: 0
        val cropLeft = left.takeIf { it >= max(2, readable.width / 80) } ?: 0
        val cropRight = right.takeIf { it >= max(2, readable.width / 80) } ?: 0
        val cropWidth = readable.width - cropLeft - cropRight
        val cropHeight = readable.height - cropTop - cropBottom
        if (cropWidth <= readable.width * MIN_REMAINING_RATIO ||
            cropHeight <= readable.height * MIN_REMAINING_RATIO ||
            (cropLeft == 0 && cropRight == 0 && cropTop == 0 && cropBottom == 0)
        ) return bitmap
        return runCatching {
            Bitmap.createBitmap(readable, cropLeft, cropTop, cropWidth, cropHeight)
        }.getOrDefault(bitmap)
    }

    private fun darkHorizontalBand(bitmap: Bitmap, fromTop: Boolean): Int {
        var count = 0
        while (count < bitmap.height / 3) {
            val y = if (fromTop) count else bitmap.height - 1 - count
            if (!isDarkRow(bitmap, y)) break
            count += 1
        }
        return count
    }

    private fun darkVerticalBand(bitmap: Bitmap, fromLeft: Boolean): Int {
        var count = 0
        while (count < bitmap.width / 3) {
            val x = if (fromLeft) count else bitmap.width - 1 - count
            if (!isDarkColumn(bitmap, x)) break
            count += 1
        }
        return count
    }

    private fun isDarkRow(bitmap: Bitmap, y: Int): Boolean {
        val step = max(1, bitmap.width / SAMPLE_COUNT)
        var samples = 0
        var dark = 0
        var x = 0
        while (x < bitmap.width) {
            samples += 1
            if (isDarkPixel(bitmap.getPixel(x, y))) dark += 1
            x += step
        }
        return samples > 0 && dark.toFloat() / samples >= DARK_SAMPLE_RATIO
    }

    private fun isDarkColumn(bitmap: Bitmap, x: Int): Boolean {
        val step = max(1, bitmap.height / SAMPLE_COUNT)
        var samples = 0
        var dark = 0
        var y = 0
        while (y < bitmap.height) {
            samples += 1
            if (isDarkPixel(bitmap.getPixel(x, y))) dark += 1
            y += step
        }
        return samples > 0 && dark.toFloat() / samples >= DARK_SAMPLE_RATIO
    }

    private fun isDarkPixel(pixel: Int): Boolean {
        if (pixel ushr 24 < 16) return false
        val red = pixel shr 16 and 0xFF
        val green = pixel shr 8 and 0xFF
        val blue = pixel and 0xFF
        return max(red, max(green, blue)) <= DARK_CHANNEL_MAX
    }

    private const val MIN_DIMENSION = 24
    private const val SAMPLE_COUNT = 64
    private const val DARK_CHANNEL_MAX = 26
    private const val DARK_SAMPLE_RATIO = 0.92f
    private const val MIN_REMAINING_RATIO = 0.55f
}
