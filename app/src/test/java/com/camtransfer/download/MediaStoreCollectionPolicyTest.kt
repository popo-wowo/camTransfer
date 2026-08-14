package com.camtransfer.download

import org.junit.Assert.assertEquals
import org.junit.Test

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
            MediaStoreTarget(MediaStoreCollectionKind.DOWNLOADS, "Download/CamTransfer"),
            MediaStoreCollectionPolicy.target("DSCF0004.RAF", "application/octet-stream"),
        )
    }
}
