package com.camtransfer.quickdownload

sealed interface QuickDownloadEntryIntent {
    data class ConfigureAndStart(val cameraID: String) : QuickDownloadEntryIntent
    data class StartSaved(val cameraID: String) : QuickDownloadEntryIntent
    data class SaveOnly(val rule: QuickDownloadRule) : QuickDownloadEntryIntent
}

object QuickDownloadEntryPolicy {
    fun action(
        configured: Boolean,
        clickedCameraID: String,
    ): QuickDownloadEntryIntent {
        require(clickedCameraID.isNotBlank()) { "clickedCameraID must not be blank" }
        return if (configured) {
            QuickDownloadEntryIntent.StartSaved(clickedCameraID)
        } else {
            QuickDownloadEntryIntent.ConfigureAndStart(clickedCameraID)
        }
    }

    fun settingsAction(rule: QuickDownloadRule): QuickDownloadEntryIntent =
        QuickDownloadEntryIntent.SaveOnly(rule)
}

class QuickDownloadPendingIntentStateHolder {
    var pending: QuickDownloadEntryIntent? = null
        private set

    fun begin(intent: QuickDownloadEntryIntent) {
        pending = intent
    }

    @Suppress("UNUSED_PARAMETER")
    fun observeCameraSelection(cameraID: String?) {
        // A later selection is presentation state. It must never rewrite the clicked camera intent.
    }

    fun clear() {
        pending = null
    }
}
