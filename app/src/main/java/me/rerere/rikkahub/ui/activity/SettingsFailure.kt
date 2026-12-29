package me.rerere.rikkahub.ui.activity

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.RikkaHubApp
import me.rerere.rikkahub.data.datastore.SettingsRecovery
import java.io.File
import java.text.DateFormat
import java.util.Date

// The regular theme and SafeModeActivity both depend on Koin and successfully decoded settings.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ComponentActivity.showSettingsFailure(): Boolean {
    val failure = (application as? RikkaHubApp)?.startupFailure ?: return false
    val canRecoverSettings = failure.step.canRecoverSettings
    setContent {
        MaterialExpressiveTheme {
            val scope = rememberCoroutineScope()
            var snapshots by remember { mutableStateOf(emptyList<File>()) }
            var selected by remember { mutableStateOf<File?>(null) }
            var confirm by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            var staged by remember { mutableStateOf(false) }
            var message by remember { mutableStateOf("可先强行停止应用再重开以重试。请勿清除应用数据。") }
            if (canRecoverSettings) LaunchedEffect(Unit) {
                try {
                    snapshots = withContext(Dispatchers.IO) { SettingsRecovery(application).snapshots() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    message = "无法访问快照，请检查存储空间并重启应用。"
                }
            }
            Surface(Modifier.fillMaxSize()) {
                Column(
                    Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(if (canRecoverSettings) "配置只读" else "启动未完成", style = MaterialTheme.typography.headlineMedium)
                    Text("${failure.step.description}失败 (${failure.reason})")
                    Text(message)
                    if (canRecoverSettings && !staged) {
                        snapshots.forEach { file ->
                            FilledTonalButton(enabled = !busy, onClick = { selected = file; confirm = true }) {
                                Text("校验并恢复快照 · ${DateFormat.getDateTimeInstance().format(Date(file.lastModified()))}")
                            }
                        }
                        TextButton(enabled = !busy, onClick = { selected = null; confirm = true }) {
                            Text("重置配置", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Button(enabled = !busy, onClick = { finishAffinity() }) { Text("关闭页面") }
                }
            }
            if (canRecoverSettings && confirm) {
                AlertDialog(
                    onDismissRequest = { confirm = false },
                    title = { Text(if (selected == null) "确认重置为默认配置？" else "确认恢复此快照？") },
                    text = { Text("下次进程启动时将替换当前配置，包括助手、服务商和凭据。不会删除聊天数据库。") },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
                    confirmButton = {
                        Button(onClick = {
                            confirm = false
                            busy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { SettingsRecovery(application).stage(selected) }
                                    staged = true
                                    message = "已暂存，尚未生效。请在系统设置中强行停止应用后重新打开。"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    message = "校验或暂存失败，未替换配置。请尝试其他快照或检查存储空间。"
                                } finally {
                                    busy = false
                                }
                            }
                        }) { Text("确认") }
                    },
                )
            }
        }
    }
    return true
}
