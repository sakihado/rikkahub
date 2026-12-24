package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.ui.components.RikkaConfirmDialog

@Composable
internal fun AcpSetupDialog(
    workspace: String,
    cwd: String,
    available: Boolean,
    selected: Boolean,
    onSelect: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.chat_control_acp_title),
        confirmText = "新建远端会话",
        dismissText = stringResource(R.string.cancel),
        confirmEnabled = available,
        onConfirm = { onSelect(true) },
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (available) {
                Text("$workspace · $cwd", style = MaterialTheme.typography.titleSmallEmphasized)
                Text("在此 Rootfs 安装并登录支持 ACP v1 的 CLI，提供可执行入口 /usr/local/bin/rikka-acp。请只使用可信的独立工作区。")
                Text("此对话的新文本会交给 CLI，不发送本地历史。Agent 能自行访问工作区和网络；仅在它请求授权时才会弹窗。每轮独立启动，续聊需要支持 session/load。")
            } else {
                Text("请选择就绪的本地 Rootfs 工作区并关闭宿主访问。暂不支持 SSH。")
            }
            if (selected) {
                TextButton(onClick = { onSelect(false) }) {
                    Text("切回本地模型")
                }
            }
        }
    }
}

@Composable
internal fun AcpPermissionDialog(
    request: AcpPermission,
    decide: (AcpPermission, AcpPermission.Option) -> Unit,
    stop: () -> Unit,
) {
    var answered by remember(request) { mutableStateOf(false) }
    RikkaConfirmDialog(
        show = true,
        title = "外部 Agent 请求授权",
        confirmText = "停止本轮",
        dismissText = null,
        onConfirm = stop,
        onDismiss = {},
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 440.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(request.title, style = MaterialTheme.typography.titleSmallEmphasized)
            Text("调用 ID：${request.toolCallId}")
            if (request.detail.isNotEmpty()) {
                Text(request.detail, style = MaterialTheme.typography.bodySmall)
            }
            request.options.forEach { option ->
                val scope = when (option.kind) {
                    "allow_once" -> "仅允许一次"
                    "allow_always" -> "始终允许"
                    "reject_once" -> "拒绝一次"
                    "reject_always" -> "始终拒绝"
                    else -> return@forEach
                }
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !answered,
                    onClick = {
                        answered = true
                        decide(request, option)
                    },
                ) {
                    Column {
                        Text(scope, style = MaterialTheme.typography.titleSmallEmphasized)
                        Text(option.name, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
