package com.camtransfer.quickdownload

import android.content.Context
import android.content.SharedPreferences
import com.camtransfer.catalog.CameraDownloadScope
import com.camtransfer.catalog.CameraMediaDateFilter
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CameraMediaFormat
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadTransferMode
import java.time.LocalDate

data class QuickDownloadRule(
    val filter: CameraMediaFilterRule,
    val transferMode: DownloadTransferMode,
    val completionPolicy: DownloadCompletionPolicy,
) {
    companion object {
        fun defaults(): QuickDownloadRule = QuickDownloadRule(
            filter = CameraMediaFilterRule(
                formats = setOf(CameraMediaFormat.JPG),
                date = CameraMediaDateFilter.All,
                downloadScope = CameraDownloadScope.NOT_DOWNLOADED,
            ),
            transferMode = DownloadTransferMode.ORIGINAL,
            completionPolicy = DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
        )
    }
}

data class QuickDownloadRuleState(
    val configured: Boolean,
    val rule: QuickDownloadRule,
) {
    companion object {
        fun defaults(): QuickDownloadRuleState = QuickDownloadRuleState(
            configured = false,
            rule = QuickDownloadRule.defaults(),
        )
    }
}

class QuickDownloadRuleStore(
    context: Context,
) {
    private val preferences: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun load(): QuickDownloadRuleState {
        if (preferences.getInt(KEY_SCHEMA_VERSION, -1) != SCHEMA_VERSION) {
            return QuickDownloadRuleState.defaults()
        }
        return runCatching {
            val configured = preferences.getBoolean(KEY_CONFIGURED, false)
            val rule = QuickDownloadRule(
                filter = CameraMediaFilterRule(
                    formats = decodeFormats(requiredString(KEY_FORMATS)),
                    date = decodeDate(),
                    downloadScope = enumValueOf(requiredString(KEY_DOWNLOAD_SCOPE)),
                ),
                transferMode = enumValueOf(requiredString(KEY_TRANSFER_MODE)),
                completionPolicy = enumValueOf(requiredString(KEY_COMPLETION_POLICY)),
            )
            QuickDownloadRuleState(configured, rule)
        }.getOrElse {
            QuickDownloadRuleState.defaults()
        }
    }

    fun save(rule: QuickDownloadRule): Boolean {
        val editor = preferences.edit().clear()
            .putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
            .putBoolean(KEY_CONFIGURED, true)
            .putString(KEY_FORMATS, encodeFormats(rule.filter.formats))
            .putString(KEY_DOWNLOAD_SCOPE, rule.filter.downloadScope.name)
            .putString(KEY_TRANSFER_MODE, rule.transferMode.name)
            .putString(KEY_COMPLETION_POLICY, rule.completionPolicy.name)
        encodeDate(editor, rule.filter.date)
        return editor.commit()
    }

    private fun requiredString(key: String): String =
        requireNotNull(preferences.getString(key, null)) { "$key is missing" }

    private fun decodeFormats(value: String): Set<CameraMediaFormat> {
        if (value == FORMATS_ALL) return emptySet()
        require(value.isNotBlank()) { "formats must not be blank" }
        val tokens = value.split(',')
        val decoded = tokens.map { enumValueOf<CameraMediaFormat>(it) }.toSet()
        require(decoded.size == tokens.size) { "formats must not contain duplicates" }
        return decoded
    }

    private fun decodeDate(): CameraMediaDateFilter = when (requiredString(KEY_DATE_KIND)) {
        DATE_ALL -> CameraMediaDateFilter.All
        DATE_TODAY -> CameraMediaDateFilter.Today
        DATE_SPECIFIC -> CameraMediaDateFilter.SpecificDay(
            LocalDate.parse(requiredString(KEY_DATE_START)),
        )
        DATE_RANGE -> CameraMediaDateFilter.Range(
            LocalDate.parse(requiredString(KEY_DATE_START)),
            LocalDate.parse(requiredString(KEY_DATE_END)),
        )
        else -> error("unknown date kind")
    }

    private fun encodeDate(
        editor: SharedPreferences.Editor,
        date: CameraMediaDateFilter,
    ) {
        when (date) {
            CameraMediaDateFilter.All -> editor.putString(KEY_DATE_KIND, DATE_ALL)
            CameraMediaDateFilter.Today -> editor.putString(KEY_DATE_KIND, DATE_TODAY)
            is CameraMediaDateFilter.SpecificDay -> editor
                .putString(KEY_DATE_KIND, DATE_SPECIFIC)
                .putString(KEY_DATE_START, date.day.toString())
            is CameraMediaDateFilter.Range -> editor
                .putString(KEY_DATE_KIND, DATE_RANGE)
                .putString(KEY_DATE_START, date.start.toString())
                .putString(KEY_DATE_END, date.end.toString())
        }
    }

    companion object {
        const val PREFERENCES_NAME = "com.camtransfer.quick_download_rule"
        const val SCHEMA_VERSION = 1

        private const val KEY_SCHEMA_VERSION = "schema_version"
        private const val KEY_CONFIGURED = "configured"
        private const val KEY_FORMATS = "formats"
        private const val KEY_DATE_KIND = "date_kind"
        private const val KEY_DATE_START = "date_start"
        private const val KEY_DATE_END = "date_end"
        private const val KEY_DOWNLOAD_SCOPE = "download_scope"
        private const val KEY_TRANSFER_MODE = "transfer_mode"
        private const val KEY_COMPLETION_POLICY = "completion_policy"
        private const val FORMATS_ALL = "ALL"
        private const val DATE_ALL = "ALL"
        private const val DATE_TODAY = "TODAY"
        private const val DATE_SPECIFIC = "SPECIFIC"
        private const val DATE_RANGE = "RANGE"

        private fun encodeFormats(formats: Set<CameraMediaFormat>): String =
            if (formats.isEmpty()) FORMATS_ALL else formats.sortedBy { it.name }.joinToString(",") { it.name }
    }
}
