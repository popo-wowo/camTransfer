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
    }
}
