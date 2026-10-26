package com.camtransfer.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadCenterExitStateTest {
    @Test fun backDuringTransferAsksBeforePausing() {
        val state = DownloadCenterExitState()
        var returns = 0
        state.requestBack(isTransferring = true) { returns++ }
        assertTrue(state.showPauseConfirmation)
        assertEquals(0, returns)
        state.continueDownloading()
        assertFalse(state.showPauseConfirmation)
        assertEquals(0, returns)
    }

    @Test fun returnWaitsForPauseCompletionAndIgnoresRepeatedRequests() {
        val state = DownloadCenterExitState()
        var returns = 0
        var pauses = 0
        var paused: (() -> Unit)? = null
        state.requestBack(isTransferring = true) { returns++ }
        val pause: (() -> Unit, () -> Unit) -> Unit = { success, _ -> pauses++; paused = success }
        state.confirmPause(pause) { returns++ }
        state.confirmPause(pause) { returns++ }
        state.requestBack(isTransferring = false) { returns++ }
        assertTrue(state.isPausing)
        assertEquals(1, pauses)
        assertEquals(0, returns)
        requireNotNull(paused).invoke()
        requireNotNull(paused).invoke()
        assertFalse(state.isPausing)
        assertEquals(1, returns)
    }

    @Test fun pauseFailureStaysOnScreenAndAllowsRetry() {
        val state = DownloadCenterExitState()
        var returns = 0
        var failed: (() -> Unit)? = null
        state.requestBack(isTransferring = true) { returns++ }
        state.confirmPause({ _, failure -> failed = failure }) { returns++ }
        requireNotNull(failed).invoke()
        assertFalse(state.isPausing)
        assertTrue(state.pauseFailed)
        assertEquals(0, returns)
        state.requestBack(isTransferring = true) { returns++ }
        assertTrue(state.showPauseConfirmation)
        assertFalse(state.pauseFailed)
    }

    @Test fun backWithoutActiveTransferReturnsImmediately() {
        val state = DownloadCenterExitState()
        var returns = 0
        state.requestBack(isTransferring = false) { returns++ }
        assertFalse(state.showPauseConfirmation)
        assertEquals(1, returns)
    }
}
