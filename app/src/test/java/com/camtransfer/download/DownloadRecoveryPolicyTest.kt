package com.camtransfer.download

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRecoveryPolicyTest {
    @Test
    fun pathKeyCanMatchAPlaceholderCandidateBeforeFreshIdentityHydration() {
        val identity = CameraMediaIdentity(
            cameraID = "camera-a",
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 3,
            captureDate = "20260802T100000",
            filename = "DSCF0001.JPG",
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        )
        assertTrue(
            DownloadRecoveryPolicy.matchesPathCandidate(
                "path:1:dcim/100_fuji:resolved-1.JPG:10:20260802T100000",
                identity,
            ),
        )
    }
}
