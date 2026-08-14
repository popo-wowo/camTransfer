package com.camtransfer.gallery

import android.graphics.Bitmap
import android.graphics.Color
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraPreviewVariant
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraGalleryDisplayTransformTest {

    @Test
    fun vendorOrientationRotatesThumbnailBeforePublication() {
        assertEquals(
            90,
            CameraGalleryDisplayRotationPolicy.autoRotationDegrees(
                metadata = CameraMediaDisplayMetadata(
                    orientation = 2,
                    imagePixelWidth = 4_000,
                    imagePixelHeight = 3_000,
                ),
                decodedWidth = 160,
                decodedHeight = 120,
                encoded = ByteArray(0),
            ),
        )
    }

    @Test
    fun thumbnailCropsLetterboxButHdPreservesFullFrame() {
        val source = Bitmap.createBitmap(80, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
            for (y in 8 until 40) {
                for (x in 0 until width) setPixel(x, y, Color.RED)
            }
        }
        val metadata = CameraMediaDisplayMetadata()

        val thumbnail = CameraGalleryBitmapDisplayTransformer.transform(
            bitmap = source,
            metadata = metadata,
            variant = CameraPreviewVariant.THUMBNAIL,
            encoded = ByteArray(0),
        )
        val hd = CameraGalleryBitmapDisplayTransformer.transform(
            bitmap = source,
            metadata = metadata,
            variant = CameraPreviewVariant.HIGH_DEFINITION,
            encoded = ByteArray(0),
        )

        assertEquals(80, thumbnail.width)
        assertEquals(32, thumbnail.height)
        assertEquals(80, hd.width)
        assertEquals(48, hd.height)
    }
}
