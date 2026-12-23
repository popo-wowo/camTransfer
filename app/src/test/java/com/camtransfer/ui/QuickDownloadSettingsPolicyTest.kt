package com.camtransfer.ui

import com.camtransfer.quickdownload.QuickDownloadRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuickDownloadSettingsPolicyTest {
    @Test
    fun firstUseSavePersistsAndStartsOriginalClickedCamera() {
        val rule = QuickDownloadRule.defaults()

        assertEquals(
            QuickDownloadSettingsSaveAction.ConfigureAndStart("camera-a", rule),
            QuickDownloadSettingsPolicy.saveAction(
                QuickDownloadSettingsMode.ConfigureAndStart("camera-a"),
                rule,
            ),
        )
    }

    @Test
    fun independentSettingsSaveOnlyPersists() {
        val rule = QuickDownloadRule.defaults()

        assertEquals(
            QuickDownloadSettingsSaveAction.SaveOnly(rule),
            QuickDownloadSettingsPolicy.saveAction(QuickDownloadSettingsMode.SaveOnly, rule),
        )
    }

    @Test
    fun backOrCancelProducesNoSaveAction() {
        assertNull(QuickDownloadSettingsPolicy.cancelAction())
    }

    @Test
    fun firstUseStartsOnlyAfterPersistenceSucceeds() {
        val action = QuickDownloadSettingsSaveAction.ConfigureAndStart(
            "camera-a",
            QuickDownloadRule.defaults(),
        )

        assertNull(QuickDownloadSettingsPolicy.startAfterSave(action, saved = false))
        assertEquals(
            "camera-a",
            QuickDownloadSettingsPolicy.startAfterSave(action, saved = true)?.cameraID,
        )
    }

    @Test
    fun saveOnlyNeverStartsEvenAfterPersistenceSucceeds() {
        val action = QuickDownloadSettingsSaveAction.SaveOnly(QuickDownloadRule.defaults())

        assertNull(QuickDownloadSettingsPolicy.startAfterSave(action, saved = true))
    }
}
