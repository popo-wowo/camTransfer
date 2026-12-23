package com.camtransfer.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaStoreCollectionPolicyTest {

    @Test
    fun routesMediaToAndroidCompatibleCollections() {
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0001.JPG", "image/jpeg"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0002.HEIF", "image/heif"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.VIDEO, "Movies/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0003.MOV", "video/quicktime"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0004.RAF", "application/octet-stream"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0005.RAF", "image/x-fuji-raf"),
        )
    }

    @Test
    fun fallsBackToFilenameWhenMimeTypeIsGeneric() {
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0100.JPG", "application/octet-stream"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.IMAGES, "Pictures/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0101.HIF", ""),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.VIDEO, "Movies/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0102.MP4", "application/octet-stream"),
        )
        assertEquals(
            MediaStoreTarget(MediaStoreCollectionKind.DOWNLOADS, "Download/CamTransfer"),
            MediaStoreCollectionPolicy.target("CAMERA_PAYLOAD.BIN", "application/octet-stream"),
        )
    }

    @Test
    fun appStagingLivesUnderFilesDirAndNeverCacheDir() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppDownloadStagingStore(context)

        val file = store.fileFor("batch-a-0", "DSCF0001.RAF")

        assertEquals(File(context.filesDir, "camera-download-staging").canonicalFile, requireNotNull(file.parentFile).canonicalFile)
        assertFalse(file.canonicalPath.startsWith(context.cacheDir.canonicalPath))
        assertTrue(file.name.endsWith(".staging"))
    }
}
