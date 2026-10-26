package com.camtransfer.download

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.runtime.CameraSessionFence
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadSubmissionIdentityContractTest {
    private val sessionID = UUID.randomUUID()
    private val request = CameraDownloadRequest(
        CameraMediaLocator(sessionID, 1, 4516),
        CameraMediaIdentity("camera-a", null, null, null, 0x3812, 691594, "", "DSCF4516.HEIF", CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE),
        DownloadTransferMode.ORIGINAL,
    )

    @Test fun normalSessionDownloadDoesNotFabricateRecoveryIdentity() {
        val submission = submission(listOf(request))
        assertEquals(request, submission.requests.single())
        assertEquals(null, DownloadRecoveryPolicy.stableMediaKey(request.identity))
    }

    @Test fun recoveryRejectsSessionOnlyIdentity() {
        assertThrows(IllegalArgumentException::class.java) { submission(listOf(request), recovery = true) }
    }

    @Test fun normalSubmissionRejectsStaleSessionLocator() {
        assertThrows(IllegalArgumentException::class.java) {
            submission(listOf(request.copy(locator = request.locator.copy(sessionID = UUID.randomUUID()))))
        }
    }

    @Test fun normalSubmissionRejectsDuplicateLocator() {
        assertThrows(IllegalArgumentException::class.java) { submission(listOf(request, request)) }
    }

    private fun submission(requests: List<CameraDownloadRequest>, recovery: Boolean = false) = CameraDownloadSubmission(
        submissionID = UUID.randomUUID(),
        rootOrigin = DownloadBatchOrigin.GALLERY_MANUAL,
        attemptKind = if (recovery) DownloadAttemptKind.RECOVERY else DownloadAttemptKind.NORMAL,
        requests = requests,
        completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
        target = CameraDownloadTarget.CameraSessionTarget(
            CameraSessionFence(sessionID, 3), if (recovery) UUID.randomUUID() else null,
        ),
    )
}
