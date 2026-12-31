package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.*
import me.rerere.rikkahub.ui.components.ai.MediaFileInputRow
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.ui.components.RikkaConfirmDialog

@Composable
internal fun SupplementPanel(chat: Conversation, vm: ChatVM, input: ChatInputState) {
    val liveStep by vm.liveSupplementStep.collectAsStateWithLifecycle()
    val execution by vm.execution.collectAsStateWithLifecycle()
    val generating = execution != null
    val target = remember(chat) { chat.supplementTarget() }
    val items = remember(chat, liveStep, generating) { chat.supplements(liveStep, generating) }
    if (target == null && items.isEmpty()) return
    var editing by remember(chat.id) { mutableStateOf<SupplementItem?>(null) }
    var saving by remember(chat.id) { mutableStateOf(false) }
    fun submit(action: ConversationAction.Supplement, done: () -> Unit = {}) {
        if (saving) return
        saving = true
        vm.supplement(action) { accepted ->
            saving = false
            if (accepted) done()
        }
    }
    if (target != null && !input.isEditing() && !input.isEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("下次推理才发送，不中断当前操作", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(modifier = Modifier.testTag("chat_supplement"), enabled = !saving, onClick = {
                val submitted = input.getContents()
                submit(ConversationAction.Supplement(target, submitted)) {
                    if (!input.isEditing() && input.getContents() == submitted) input.clearInput()
                }
            }) { Text("补充") }
        }
    }
    if (items.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 132.dp)) {
        items(items, key = { it.input.id.toString() }) { item ->
            val status = when (item.state) {
                SupplementState.WAITING -> if (item.recall == null) "等待下次推理" else "当前无法发送"
                SupplementState.PREPARING -> "正在准备"
                SupplementState.SENDING -> "请求进行中"
                SupplementState.SENT -> "已随请求发出，未采纳"
                SupplementState.UNKNOWN -> "发送结果不明"
                SupplementState.UNSENT -> "确定未发"
            }
            val text = item.input.parts.joinToString(" ") { (it as? UIMessagePart.Text)?.text ?: "[附件]" }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("补充 · $status：$text", Modifier.weight(1f), maxLines = 2, style = MaterialTheme.typography.bodySmall)
                if (target != null && item.editable != null) {
                    TextButton(enabled = !saving, onClick = { editing = item }) { Text("编辑") }
                    TextButton(enabled = !saving, onClick = {
                        submit(ConversationAction.Supplement(target, null, item.editable))
                    }) { Text("撤回") }
                } else {
                    TextButton(onClick = { editing = item }) { Text("查看") }
                    item.recall?.let { recall ->
                        TextButton(enabled = !saving, onClick = { submit(recall) }) { Text("撤回为未发") }
                    }
                }
            }
        }
    }
    editing?.let { item ->
        val editor = remember(item) { ChatInputState().apply {
            editingMessage = item.input.id
            setContents(item.input.parts)
        } }
        val canEdit = target != null && item.editable != null && item in items
        val canReturn = item.state == SupplementState.UNSENT && input.isEmpty() && !input.isEditing() && item in items
        RikkaConfirmDialog(
            show = true, title = if (canEdit) "编辑补充" else "用户补充",
            confirmText = when { canEdit -> "保存"; canReturn -> "取回到输入框"; else -> "关闭" },
            dismissText = "取消", confirmEnabled = !saving && !editor.isEmpty(),
            onConfirm = {
                if (canEdit) {
                    submit(ConversationAction.Supplement(checkNotNull(target), editor.getContents(), item.editable)) { editing = null }
                } else {
                    if (canReturn) input.takeBackIfEmpty(item.input.parts)
                    editing = null
                }
            },
            onDismiss = { editing = null },
        ) {
            Column {
                if (editor.messageContent.isNotEmpty()) MediaFileInputRow(editor, readOnly = !canEdit)
                TextField(state = editor.textContent, readOnly = !canEdit, modifier = Modifier.fillMaxWidth())
                if (!canEdit && !canReturn) Text("可在此复制文字，不会替换输入框内容。")
            }
        }
    }
}
