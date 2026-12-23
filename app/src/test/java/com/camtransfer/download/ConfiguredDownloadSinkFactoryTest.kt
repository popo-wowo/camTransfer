package com.camtransfer.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.service.DownloadFolderSaveMode
import com.camtransfer.service.DownloadFolderSettings
import com.camtransfer.service.DownloadFolderSettingsStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ConfiguredDownloadSinkFactoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun ruleModeUsesSettingsForMediaStoreRelativePath() {
        val store = DownloadFolderSettingsStore(context)
        store.save(
            DownloadFolderSettings(
                saveMode = DownloadFolderSaveMode.RULE_MEDIASTORE,
                rootFolderName = "Travel Imports",
                includeCameraName = true,
                includeDateFolder = true,
            ),
        )
        val factory = ConfiguredDownloadSinkFactory(context, store)

        val target = factory.targetForNew(media("DSCF0001.JPG", "20260806"))

        assertEquals("Pictures/Travel Imports/camera-a/2026-08-06", target.relativePath)
        assertEquals(null, target.customTreeUri)
        assertEquals(DownloadSinkType.MEDIA_STORE, factory.forNew().sinkType)
    }

    @Test
    fun customTreeRoutesNewDownloadsToSafAndCarriesTreeUri() {
        val store = DownloadFolderSettingsStore(context)
        store.save(
            DownloadFolderSettings(
                saveMode = DownloadFolderSaveMode.CUSTOM_TREE,
                customTreeUri = "content://com.example.documents/tree/primary%3ACameraDrops",
                customTreeLabel = "CameraDrops",
            ),
        )
        val factory = ConfiguredDownloadSinkFactory(context, store)

        val target = factory.targetForNew(media("DSCF0001.JPG", "20260806"))

        assertEquals("CamTransfer/camera-a/2026-08-06", target.relativePath)
        assertTrue(target.customTreeUri!!.contains("CameraDrops"))
        assertEquals(DownloadSinkType.SAF_DOCUMENT, factory.forNew().sinkType)
        assertEquals(DownloadSinkType.MEDIA_STORE, factory.forRecovery(DownloadSinkType.MEDIA_STORE.name).sinkType)
    }

    private fun media(filename: String, captureDate: String): CameraMediaReference = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = "camera-a",
            storageIdentity = "1",
            persistentObjectUID = "uid-1",
            parentPathFingerprint = "root",
            format = 1,
            size = 3,
            captureDate = captureDate,
            filename = filename,
            strength = CameraMediaIdentityStrength.PERSISTENT_UID,
        ),
        locator = CameraMediaLocator(UUID.randomUUID(), 1, 42),
    )
}
