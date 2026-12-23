package io.github.gcbond.openhc.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.diagnostics.DiagnosticsExport
import io.github.gcbond.openhc.diagnostics.LogExport
import io.github.gcbond.openhc.diagnostics.LogRecorder

/**
 * 设置页「诊断」一组：
 * - 「导出」：一键存到固定位置（[DiagnosticsExport]）；
 * - 「另存到指定目录」：车主自己挑地方（插了 U 盘、或者车机的「下载」里看不到文件时用，[LogExport.launchSave]）；
 * - 「分享」：直接发给别人（[LogExport.share]）。
 *
 * 导出要读写几 MB 文件，都放在后台线程上做，完成后在行下面显示存到了哪里（或者为什么没存成）。
 */
@Composable
internal fun DiagnosticsSettingsSection() {
    val context = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    // 三个动作各用各的提示：共用一份的话，点「清空」会同时显示在「导出」「另存」下面。
    var note by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var saveNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var clearNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // 系统没有文件选择器时，用应用自己的目录列表；null 表示没在挑。
    var folderPicker by remember { mutableStateOf<List<LogExport.Volume>?>(null) }

    /**
     * 在后台线程跑 [work]，回到界面线程把结果交给 [deliver]。
     * 每行传自己的 deliver，免得一个按钮的提示显示到别的行下面。
     */
    fun background(deliver: (Pair<String, Boolean>) -> Unit, work: () -> Pair<String, Boolean>) {
        busy = true
        note = null
        saveNote = null
        clearNote = null
        val main = Handler(Looper.getMainLooper())
        Thread({
            val result = work()
            main.post {
                busy = false
                deliver(result)
            }
        }, "OpenHC-DiagExport").start()
    }

    // 系统的「另存为」界面：结果回来时把报告写进用户挑的位置。
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            busy = false
            note = context.getString(R.string.log_export_cancelled) to false
            return@rememberLauncherForActivityResult
        }
        val app = context.applicationContext
        background({ saveNote = it }) { LogExport.finishSave(app, uri) to false }
    }

    SettingsGroup(stringResource(R.string.settings_group_diagnostics)) {
        // 诊断日志统一开关：关掉后不再往文件里写（排查问题时再打开）。
        var logging by remember { mutableStateOf(LogRecorder.isEnabled()) }
        SwitchRow(
            title = "记录诊断日志",
            checked = logging,
            description = "关闭后不再往文件里写诊断日志（省存储和一点性能）；需要排查问题时再打开。",
            onCheckedChange = { on ->
                logging = on
                LogRecorder.setEnabled(context, on)
            },
        )
        LogViewRow()

        GroupRow(spacing = 8.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    stringResource(R.string.settings_diag_export),
                    stringResource(R.string.settings_diag_export_hint),
                    modifier = Modifier.weight(1f),
                    summary = stringResource(R.string.settings_diag_export_summary),
                )
                ActionButton(
                    text = stringResource(if (busy) R.string.settings_diag_exporting else R.string.settings_diag_export_button),
                    enabled = !busy,
                    onClick = {
                        val app = context.applicationContext
                        background({ note = it }) {
                            when (val result = DiagnosticsExport.export(app)) {
                                is DiagnosticsExport.Result.Saved ->
                                    app.getString(R.string.settings_diag_saved, result.location) to false
                                is DiagnosticsExport.Result.Failed ->
                                    app.getString(R.string.settings_diag_failed, result.reason) to true
                            }
                        }
                    },
                )
            }
            note?.let { (text, warn) -> RowNote(text, warn) }
        }

        GroupRow(spacing = 8.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    stringResource(R.string.settings_diag_save_as),
                    stringResource(R.string.settings_diag_save_as_hint),
                    modifier = Modifier.weight(1f),
                )
                ActionButton(
                    text = stringResource(R.string.settings_diag_save_as),
                    enabled = !busy,
                    onClick = {
                        // 系统有「另存为」界面就让用户自己挑目录；没有（老车机常被 ROM 裁掉）就改用
                        // 应用自己的目录列表，把能写的位置列出来让车主挑。两种情况都不偷偷改写到固定目录。
                        if (LogExport.hasChosenFolderUi(context)) {
                            val intent = LogExport.saveIntent()
                            if (intent != null) {
                                note = null
                                saveAs.launch(intent)
                                return@ActionButton
                            }
                        }
                        val volumes = LogExport.writableVolumes(context)
                        if (volumes.isEmpty()) {
                            note = context.getString(R.string.settings_log_save_as_unavailable) to true
                            return@ActionButton
                        }
                        folderPicker = volumes
                    },
                )
            }
            folderPicker?.let { volumes ->
                for (volume in volumes) {
                    ActionButton(
                        text = "${volume.label}  ${volume.dir.absolutePath}",
                        enabled = !busy,
                        onClick = {
                            folderPicker = null
                            val app = context.applicationContext
                            background({ saveNote = it }) { LogExport.saveToVolume(app, volume) to false }
                        },
                    )
                }
                ActionButton(
                    text = stringResource(R.string.settings_log_picker_cancel),
                    enabled = !busy,
                    onClick = { folderPicker = null },
                )
            }
            saveNote?.let { (text, warn) -> RowNote(text, warn) }
        }

        GroupRow(spacing = 8.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    stringResource(R.string.settings_diag_share),
                    stringResource(R.string.settings_diag_share_hint),
                    modifier = Modifier.weight(1f),
                )
                ActionButton(
                    text = stringResource(R.string.settings_diag_share),
                    enabled = !busy,
                    onClick = {
                        val app = context.applicationContext
                        background({ note = it }) {
                            if (LogExport.share(app)) {
                                app.getString(R.string.settings_diag_share) to false
                            } else {
                                app.getString(R.string.log_share_failed) to true
                            }
                        }
                    },
                )
            }
        }

        // 清空日志：日志一直自动记（超过上限会自动清），想自己清一遍时用这个。
        GroupRow(spacing = 8.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    stringResource(R.string.settings_diag_clear),
                    stringResource(R.string.settings_diag_clear_hint),
                    modifier = Modifier.weight(1f),
                )
                ActionButton(
                    text = stringResource(R.string.settings_diag_clear_button),
                    enabled = !busy,
                    onClick = {
                        background({ clearNote = it }) {
                            val freed = LogRecorder.clear()
                            val text = if (freed <= 0) {
                                context.getString(R.string.settings_diag_clear_empty)
                            } else {
                                context.getString(R.string.settings_diag_cleared, freed / 1024)
                            }
                            text to false
                        }
                    },
                )
            }
            clearNote?.let { (text, warn) -> RowNote(text, warn) }
        }
    }
}
