package com.camtransfer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class DownloadCenterExitState {
    var showPauseConfirmation by mutableStateOf(false)
        private set
    var isPausing by mutableStateOf(false)
        private set
    var pauseFailed by mutableStateOf(false)
        private set

    fun requestBack(isTransferring: Boolean, onBack: () -> Unit) {
        if (isPausing) return
        pauseFailed = false
        if (isTransferring) showPauseConfirmation = true else onBack()
    }

    fun continueDownloading() {
        showPauseConfirmation = false
    }

    fun confirmPause(
        pause: (onPaused: () -> Unit, onFailure: () -> Unit) -> Unit,
        onBack: () -> Unit,
    ) {
        if (isPausing || !showPauseConfirmation) return
        showPauseConfirmation = false
        isPausing = true
        pauseFailed = false
        var completed = false
        pause(
            {
                if (!completed) {
                    completed = true
                    isPausing = false
                    onBack()
                }
            },
            {
                if (!completed) {
                    completed = true
                    isPausing = false
                    pauseFailed = true
                }
            },
        )
    }
}
