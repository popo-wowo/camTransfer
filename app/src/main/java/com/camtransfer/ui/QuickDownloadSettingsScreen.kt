package com.camtransfer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.camtransfer.catalog.CameraDownloadScope
import com.camtransfer.catalog.CameraMediaDateFilter
import com.camtransfer.catalog.CameraMediaFilterRule
import com.camtransfer.catalog.CameraMediaFormat
import com.camtransfer.download.DownloadCompletionPolicy
import com.camtransfer.download.DownloadTransferMode
import com.camtransfer.quickdownload.QuickDownloadRule
import com.camtransfer.quickdownload.QuickDownloadStartRequest
import java.time.LocalDate

sealed interface QuickDownloadSettingsMode {
    data class ConfigureAndStart(val cameraID: String) : QuickDownloadSettingsMode
    data object SaveOnly : QuickDownloadSettingsMode
}

sealed interface QuickDownloadSettingsSaveAction {
    val rule: QuickDownloadRule

    data class ConfigureAndStart(
        val cameraID: String,
        override val rule: QuickDownloadRule,
    ) : QuickDownloadSettingsSaveAction

    data class SaveOnly(override val rule: QuickDownloadRule) : QuickDownloadSettingsSaveAction
}

object QuickDownloadSettingsPolicy {
    fun saveAction(
        mode: QuickDownloadSettingsMode,
        rule: QuickDownloadRule,
    ): QuickDownloadSettingsSaveAction = when (mode) {
        is QuickDownloadSettingsMode.ConfigureAndStart ->
            QuickDownloadSettingsSaveAction.ConfigureAndStart(mode.cameraID, rule)
        QuickDownloadSettingsMode.SaveOnly -> QuickDownloadSettingsSaveAction.SaveOnly(rule)
    }

    fun cancelAction(): QuickDownloadSettingsSaveAction? = null

    fun startAfterSave(
        action: QuickDownloadSettingsSaveAction,
        saved: Boolean,
    ): QuickDownloadStartRequest? = when {
        !saved -> null
        action is QuickDownloadSettingsSaveAction.ConfigureAndStart ->
            QuickDownloadStartRequest(action.cameraID, action.rule)
        else -> null
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun QuickDownloadSettingsScreen(
    initialRule: QuickDownloadRule,
    mode: QuickDownloadSettingsMode,
    onSave: (QuickDownloadSettingsSaveAction) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("快速下载参数")
        SettingSection("下载格式") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CameraMediaFormat.entries.forEach { format ->
                    FilterChip(
                        selected = format in rule.filter.formats,
                        onClick = {
                            val formats = if (format in rule.filter.formats) {
                                (rule.filter.formats - format).ifEmpty { rule.filter.formats }
                            } else {
                                rule.filter.formats + format
                            }
                            rule = rule.copy(filter = rule.filter.copy(formats = formats))
                        },
                        label = { Text(format.name) },
                    )
                }
            }
        }
        SettingSection("日期") {
            ChoiceRow(
                choices = listOf(
                    "全部日期" to CameraMediaDateFilter.All,
                    "今天" to CameraMediaDateFilter.Today,
                    "指定日期" to CameraMediaDateFilter.SpecificDay(LocalDate.now()),
                ),
                selected = rule.filter.date,
                onSelected = { rule = rule.copy(filter = rule.filter.copy(date = it)) },
            )
        }
        SettingSection("下载范围") {
            ChoiceRow(
                choices = CameraDownloadScope.entries.map { it.name to it },
                selected = rule.filter.downloadScope,
                onSelected = { rule = rule.copy(filter = rule.filter.copy(downloadScope = it)) },
            )
        }
        SettingSection("下载质量") {
            ChoiceRow(
                choices = listOf(
                    "原图" to DownloadTransferMode.ORIGINAL,
                    "压缩" to DownloadTransferMode.COMPRESSED,
                ),
                selected = rule.transferMode,
                onSelected = { rule = rule.copy(transferMode = it) },
            )
        }
        SettingSection("完成后") {
            ChoiceRow(
                choices = listOf(
                    "断开并返回首页" to DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
                    "返回相册" to DownloadCompletionPolicy.KEEP_SESSION_AND_RETURN_GALLERY,
                ),
                selected = rule.completionPolicy,
                onSelected = { rule = rule.copy(completionPolicy = it) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                Text("取消")
            }
            Button(
                onClick = { onSave(QuickDownloadSettingsPolicy.saveAction(mode, rule)) },
                modifier = Modifier.weight(1f),
            ) {
                Text(if (mode is QuickDownloadSettingsMode.ConfigureAndStart) "开始下载" else "保存")
            }
        }
    }
}

@Composable
private fun SettingSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title)
        content()
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun <T> ChoiceRow(
    choices: List<Pair<String, T>>,
    selected: T,
    onSelected: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { (label, value) ->
            FilterChip(
                selected = value == selected,
                onClick = { onSelected(value) },
                label = { Text(label) },
            )
        }
    }
}
