package com.camtransfer.quickdownload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.catalog.CameraDownloadScope
import com.camtransfer.catalog.CameraMediaDateFilter
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CameraMediaFormat
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadTransferMode
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QuickDownloadRuleStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        context.getSharedPreferences(QuickDownloadRuleStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun defaultsAreJpgAllDatesNotDownloadedOriginalDisconnectHomeButNotConfigured() {
        val state = QuickDownloadRuleStore(context).load()

        assertFalse(state.configured)
        assertEquals(setOf(CameraMediaFormat.JPG), state.rule.filter.formats)
        assertEquals(CameraMediaDateFilter.All, state.rule.filter.date)
        assertEquals(CameraDownloadScope.NOT_DOWNLOADED, state.rule.filter.downloadScope)
        assertEquals(DownloadTransferMode.ORIGINAL, state.rule.transferMode)
        assertEquals(DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION, state.rule.completionPolicy)
    }

    @Test
    fun roundTripsConfiguredRuleAcrossStoreRecreation() {
        val rule = QuickDownloadRule(
            filter = CameraMediaFilterRule(
                formats = setOf(CameraMediaFormat.HEIF, CameraMediaFormat.RAW),
                date = CameraMediaDateFilter.Range(
                    LocalDate.of(2026, 8, 1),
                    LocalDate.of(2026, 8, 14),
                ),
                downloadScope = CameraDownloadScope.ALL,
            ),
            transferMode = DownloadTransferMode.COMPRESSED,
            completionPolicy = DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
        )

        QuickDownloadRuleStore(context).save(rule)
        val restored = QuickDownloadRuleStore(context).load()

        assertTrue(restored.configured)
        assertEquals(rule, restored.rule)
    }

    @Test
    fun corruptOrUnknownValuesFailClosedToUnconfiguredDefaults() {
        context.getSharedPreferences(QuickDownloadRuleStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("schema_version", QuickDownloadRuleStore.SCHEMA_VERSION)
            .putBoolean("configured", true)
            .putString("formats", "JPG,UNKNOWN")
            .putString("date_kind", "ALL")
            .putString("download_scope", "NOT_DOWNLOADED")
            .putString("transfer_mode", "ORIGINAL")
            .putString("completion_policy", "DISCONNECT_AFTER_COMPLETION")
            .commit()

        val restored = QuickDownloadRuleStore(context).load()

        assertEquals(QuickDownloadRuleState.defaults(), restored)
    }

    @Test
    fun unknownSchemaFailsClosedEvenWhenConfiguredWasTrue() {
        context.getSharedPreferences(QuickDownloadRuleStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("schema_version", 999)
            .putBoolean("configured", true)
            .commit()

        assertEquals(QuickDownloadRuleState.defaults(), QuickDownloadRuleStore(context).load())
    }
}
