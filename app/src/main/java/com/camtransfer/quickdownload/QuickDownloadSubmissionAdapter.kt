package com.camtransfer.quickdownload

/**
 * Task 4 integration seam. The final adapter must translate this stable request into the unified
 * CameraDownloadSubmission path. It must not construct or execute the legacy DownloadBatchRequest.
 *
 * Final integration checklist:
 * 1. Load the saved rule and retain [QuickDownloadStartRequest.cameraID] from the clicked card.
 * 2. Resolve an EPHEMERAL catalog and hydrate only the matched stable identities.
 * 3. Translate those identities to Task 4's unified CameraDownloadSubmission.
 * 4. Submit through the Runtime mailbox and publish an acknowledged navigation effect.
 */
data class QuickDownloadStartRequest(
    val cameraID: String,
    val rule: QuickDownloadRule,
)

fun interface QuickDownloadSubmissionAdapter {
    suspend fun submit(request: QuickDownloadStartRequest)
}
