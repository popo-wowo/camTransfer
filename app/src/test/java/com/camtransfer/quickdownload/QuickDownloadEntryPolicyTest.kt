package com.camtransfer.quickdownload

import org.junit.Assert.assertEquals
import org.junit.Test

class QuickDownloadEntryPolicyTest {
    @Test
    fun firstTapConfiguresAndStartsClickedCamera() {
        assertEquals(
            QuickDownloadEntryIntent.ConfigureAndStart("camera-a"),
            QuickDownloadEntryPolicy.action(configured = false, clickedCameraID = "camera-a"),
        )
    }

    @Test
    fun subsequentTapStartsSavedRuleForClickedCamera() {
        assertEquals(
            QuickDownloadEntryIntent.StartSaved("camera-b"),
            QuickDownloadEntryPolicy.action(configured = true, clickedCameraID = "camera-b"),
        )
    }

    @Test
    fun pendingConfigureIntentKeepsOriginalCameraWhenSelectionChanges() {
        val holder = QuickDownloadPendingIntentStateHolder()
        holder.begin(QuickDownloadEntryIntent.ConfigureAndStart("camera-a"))

        holder.observeCameraSelection("camera-b")

        assertEquals(
            QuickDownloadEntryIntent.ConfigureAndStart("camera-a"),
            holder.pending,
        )
    }
}
