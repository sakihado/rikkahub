package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UserOrigin
import me.rerere.rikkahub.data.ai.context.userOrigin
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.*
import me.rerere.rikkahub.data.ai.tools.REQUEST_COMPACTION
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.ui.CardGroup
import kotlin.uuid.Uuid

internal sealed interface ContextPage {
    data object Overview : ContextPage
    data object Work : ContextPage
    data object Protected : ContextPage
    data object Records : ContextPage
    data class Detail(val id: Uuid) : ContextPage
    data class Protect(val id: Uuid) : ContextPage
    data class Summary(val id: Uuid) : ContextPage
    data class Trim(val id: Uuid) : ContextPage
    data class Exclusion(val id: Uuid) : ContextPage
    data class Tool(val id: Uuid, val index: Int) : ContextPage
    data class Handoff(val id: Uuid) : ContextPage
}

internal class ContextControls(val history: ContextHistory, val busy: Boolean, val open: (ContextPage) -> Unit)
internal val LocalContextControls = compositionLocalOf<ContextControls?> { null }

internal fun MessageContextStatus.labels(): List<String> = buildList {
    if (excluded) {
        add("已排除上下文")
        return@buildList
    }
    if (bodyPinned) add(if (whole && tools.isNotEmpty()) "整条已保护" else "正文已保护")
    if (!whole && tools.any { it.pinned }) add("工具已保护 ${tools.count { it.pinned }}/${tools.size}")
    if (body == "REFERENCE") add("正文见有效决定")
    if (body == "SUMMARY") add("本条使用摘要")
    if (coveredCount > 0) add(if (coveredCount == total) "已纳入交接摘要" else "部分已交接")
    val trimmed = tools.count { it.representation == "REFERENCE" }
    if (trimmed > 0) add("工具已裁剪 $trimmed/${tools.size}")
    if (temporary) add("下次保留")
}

@Composable
internal fun ContextLabel(message: UIMessage) {
    val controls = LocalContextControls.current
    val status = controls?.history?.statusFor(message.id)
    val source = when (status?.origin ?: message.userOrigin) {
        UserOrigin.ASSIGNMENT -> stringResource(R.string.collaboration_assignment)
        UserOrigin.REPORT -> stringResource(R.string.collaboration_report)
        UserOrigin.DELEGATED -> stringResource(R.string.chat_message_debug_send_source)
        UserOrigin.AUTHORED -> stringResource(R.string.chat_message_authored_source)
        else -> null
    }
    val labels = listOfNotNull(source) + status?.labels().orEmpty()
    if (labels.isEmpty()) return
    val full = labels.joinToString(" · ")
    BoxWithConstraints {
        val narrow = maxWidth < 235.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        val limit = if (narrow) 1 else 2
        val short = if (labels.size > limit) labels.take(limit).joinToString(" · ") + " +${labels.size - limit}" else full
        Text(short, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { contentDescription = full }
                .clickable(enabled = controls != null) { controls?.open(ContextPage.Detail(message.id)) })
    }
}

@Composable
internal fun toolContextAction(id: Uuid?, index: Int): (() -> Unit)? {
    val controls = LocalContextControls.current ?: return null
    if (id == null || index < 0) return null
    val part = controls.history.cards[id]?.locate(index)?.let { (original, slot) ->
        controls.history.byId[original]?.parts?.getOrNull(slot)
    } ?: controls.history.byId[id]?.parts?.getOrNull(index)
    if (part is UIMessagePart.Tool && part.toolName == SESSION_STATE) return { controls.open(ContextPage.Work) }
    if (part is UIMessagePart.Tool && part.toolName == REQUEST_COMPACTION) return { controls.open(ContextPage.Records) }
    return { controls.open(ContextPage.Tool(id, index)) }
}

@Composable
internal fun ToolContextButton(action: () -> Unit) {
    Text("⋮", fontSize = 18.sp, modifier = Modifier.semantics { contentDescription = "工具上下文详情" }
        .clickable(onClick = action).padding(horizontal = 8.dp))
}

@Composable
internal fun ContextLinks(dismiss: () -> Unit) {
    val controls = LocalContextControls.current ?: return
    CardGroup {
        item(onClick = { dismiss(); controls.open(ContextPage.Overview) }) { Text("上下文详情") }
        item(onClick = { dismiss(); controls.open(ContextPage.Work) }) { Text("会话工作笔记") }
        item(onClick = { dismiss(); controls.open(ContextPage.Records) }) { Text("交接与维护记录") }
        item(onClick = { dismiss(); controls.open(ContextPage.Protected) }) { Text("受保护内容") }
    }
}

@Composable
internal fun ContextHost(
    conversation: Conversation,
    busy: Boolean,
    execute: suspend (ContextCommand) -> ContextResponse,
    revise: suspend (Uuid, String?, String) -> Unit,
    editAgreement: suspend (String, Boolean, String) -> Unit,
    content: @Composable () -> Unit,
) {
    val history = remember(conversation.messageNodes, conversation.contextState) { ContextHistory(conversation) }
    var page by remember(conversation.id) { mutableStateOf<ContextPage?>(null) }
    val controls = remember(history, busy) { ContextControls(history, busy) { page = it } }
    CompositionLocalProvider(LocalContextControls provides controls, content = content)
    page?.let { target ->
        key(conversation.id, target) {
            ContextSheet(controls, target, execute, revise, editAgreement) { page = null }
        }
    }
}

private fun representation(value: String) = when (value) {
    "EXCLUDED" -> "已排除上下文"
    "ORIGINAL" -> "原文"
    "PREVIEW" -> "归档预览"
    "COVERED" -> "已交接"
    "REFERENCE" -> "已裁剪，可回读"
    "SUMMARY" -> "使用单条摘要"
    "MIXED" -> "部分已交接"
    else -> "无正文"
}

@Composable
private fun ContextSheet(
    controls: ContextControls,
    page: ContextPage,
    execute: suspend (ContextCommand) -> ContextResponse,
    revise: suspend (Uuid, String?, String) -> Unit,
    editAgreement: suspend (String, Boolean, String) -> Unit,
    dismiss: () -> Unit,
) {
    val history = controls.history
    val open = controls.open
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val enabled = !running && !controls.busy
    fun run(work: suspend () -> Unit) {
        if (running) return
        running = true
        error = null
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "操作失败"
            } finally {
                running = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = dismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            when (page) {
                ContextPage.Overview, ContextPage.Protected -> {
                    Heading(if (page == ContextPage.Protected) "受保护内容" else "上下文详情")
                    Text("当前分支 ${history.branch.size} 条消息 · ${history.checkpoints.size} 份交接")
                    TextButton(onClick = { open(ContextPage.Work) }) { Text("会话工作笔记") }
                    TextButton(onClick = { open(ContextPage.Records) }) { Text("交接与维护记录") }
                    val statuses = history.statuses.values.filter { if (page == ContextPage.Protected) it.protected else it.labels().isNotEmpty() }
                    if (statuses.isEmpty()) Text("暂无特殊状态")
                    var limit by remember { mutableIntStateOf(40) }
                    CardGroup {
                        statuses.take(limit).forEach { status ->
                            val message = history.byId.getValue(status.messageId)
                            item(onClick = { open(ContextPage.Detail(message.id)) },
                                supportingContent = { Text(status.labels().joinToString(" · ")) }) {
                                Text(message.bodyText.take(60).ifBlank { "${status.tools.size} 个工具结果" }, maxLines = 2)
                            }
                        }
                    }
                    if (limit < statuses.size) TextButton(onClick = { limit += 40 }) { Text("显示更多") }
                }
                ContextPage.Work -> {
                    val work = history.work
                    val note = work.agreement
                    val version = remember { history.branchVersion }
                    var text by remember { mutableStateOf(note?.text.orEmpty()) }
                    var locked by remember { mutableStateOf(note?.locked == true) }
                    Heading("会话工作笔记")
                    Text("仅用于当前分支，不写入助手长期记忆。Agent 不能修改你的约定。")
                    OutlinedTextField(text, { if (it.length <= AGREEMENT_LIMIT) text = it },
                        modifier = Modifier.fillMaxWidth(), enabled = enabled && note?.locked != true,
                        label = { Text("用户约定") }, minLines = 2, maxLines = 8,
                        supportingText = { Text("${text.length} / $AGREEMENT_LIMIT") })
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(locked, { locked = it }, enabled = enabled && (locked || text.isNotBlank()))
                        Text("锁定约定")
                        Spacer(Modifier.weight(1f))
                        Button(enabled = enabled && (!locked || text.isNotBlank()) &&
                            (text != note?.text.orEmpty() || locked != (note?.locked == true)), onClick = {
                            run { editAgreement(text, locked, version); dismiss() }
                        }) { Text(if (note?.locked == true) "解锁" else "保存") }
                    }
                    Text("Agent 状态与工作资料", style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(work.agentText().ifBlank { "暂无进行中的工作" }) }
                }
                ContextPage.Records -> {
                    Heading("交接与维护记录")
                    if (history.checkpoints.isEmpty() && history.state.records.isEmpty()) Text("暂无记录")
                    CardGroup {
                        history.checkpoints.asReversed().forEach { entry ->
                            item(onClick = { open(ContextPage.Handoff(entry.id)) },
                                supportingContent = { Text("${history.sourceSlices(entry).size} 条来源 · ${entry.durationMs ?: 0} ms") }) {
                                Text((if (entry.evidence != null) "阶段 · " else "") + when (entry.automatic) {
                                    true -> "自动交接"
                                    false -> "手动交接"
                                    null -> "旧版交接"
                                } + (entry.createdAt?.let { " · " + DateFormat.getDateTimeInstance().format(Date(it)) } ?: ""))
                            }
                        }
                    }
                    history.maintenanceFollowUp()?.let { stats ->
                        Text("${stringResource(R.string.maintenance_follow_up)}: ${stats.cacheRead ?: "—"} / ${stats.historyReads ?: "—"}")
                    }
                    history.state.records.asReversed().forEach { record ->
                        val basis = when (record.inputBasis) {
                            "last_usage" -> "历史用量"
                            "live_usage" -> "连续校准"
                            else -> "本地估算"
                        }
                        Text("${record.reason} · ${record.result} · ${record.elapsedMs} ms\n" +
                            (record.decisionInput?.let { "决策输入 $it（$basis）· 实测基准 ${record.reportedBase ?: "—"}\n" } ?: "") +
                            (if (record.manualIntent != null) "历史估算" else "本地估算") +
                            " ${record.before} → ${record.afterTrim} → ${record.after} tokens" +
                            (if (record.manualIntent == null || record.shortfall != null) " · 目标 ${record.target}" else "") +
                            " · 摘要调用 ${record.summaryCalls ?: "—"}\n" +
                            (record.folded?.let { "连参数精简 $it 项 · 合并索引 ${record.indexed ?: "—"} 项\n" } ?: "") +
                            "预计释放 ${record.estimatedNetTokens ?: "—"} · 复测释放 ${record.before - record.after} tokens\n" +
                            "保护 ${record.protectedCount} 项 · 近期正文 ${record.recentTokens} · 保留 ${record.batches} 批 · 裁剪 ${record.trimmed} 项 · 附件 ${record.attachments}" +
                            (record.shortfall?.takeIf { it > 0 }?.let { "\n距目标还差 $it tokens" } ?: ""),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                is ContextPage.Handoff -> {
                    val entry = history.checkpoints.find { it.id == page.id }
                    if (entry == null) { Text("交接已失效"); return@Column }
                    val version = remember { history.branchVersion }
                    val affected = history.state.descendants(entry.id).size
                    val slices = history.sourceSlices(entry)
                    val count = slices.map { it.messageId }.distinct().size
                    val impact = "涉及 $count 条消息、${slices.sumOf { it.parts.size }} 个单元。修改或删除会使 $affected 个后续版本失效。"
                    Heading(if (entry.evidence != null) "阶段交接摘要" else "历史交接摘要")
                    Text(impact)
                    Text("估算 ${entry.inputTokens ?: "—"} → ${entry.outputTokens ?: "—"} tokens · ${entry.durationMs ?: "—"} ms")
                    entry.parentId?.let { parent -> TextButton(onClick = { open(ContextPage.Handoff(parent)) }) { Text("查看上一版") } }
                    var editing by remember(entry) { mutableStateOf(false) }
                    var draft by remember(entry) { mutableStateOf(entry.handoff) }
                    var confirm by remember { mutableStateOf(false) }
                    var delete by remember { mutableStateOf(false) }
                    if (editing) OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), maxLines = 14)
                    else SelectionContainer { Text(entry.handoff) }
                    Row {
                        TextButton(enabled = enabled && draft.isNotBlank(), onClick = {
                            if (editing) { delete = false; confirm = true } else editing = true
                        }) { Text(if (editing) "保存修改" else "编辑摘要") }
                        TextButton(enabled = enabled, onClick = { delete = true; confirm = true }) { Text("删除交接") }
                    }
                    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                        title = { Text(if (delete) "删除共享交接？" else "修改共享交接？") }, text = { Text(impact) },
                        confirmButton = { TextButton(onClick = {
                            confirm = false
                            run { revise(entry.id, if (delete) null else draft, version); open(ContextPage.Records) }
                        }) { Text("确认") } })
                }
                else -> {
                    val id = when (page) {
                        is ContextPage.Detail -> page.id
                        is ContextPage.Tool -> page.id
                        is ContextPage.Trim -> page.id
                        is ContextPage.Summary -> page.id
                        is ContextPage.Protect -> page.id
                        is ContextPage.Exclusion -> page.id
                    }
                    val status = history.statusFor(id)
                    if (status == null) { Text("消息不在当前分支"); return@Column }
                    val originalVersion = remember { status.version }
                    val canWrite = enabled && status.editable && originalVersion == status.version
                    if (!canWrite && !running) Text("生成中、协议不完整或消息已变化，请稍后重新打开。")
                    fun command(action: ContextAction, index: Int = -1, text: String = "", trim: Boolean = false) =
                        ContextCommand(id, originalVersion, action, index, text, trim)
                    fun apply(action: ContextAction, index: Int = -1, text: String = "", trim: Boolean = false) {
                        run { execute(command(action, index, text, trim)).let { dismiss() } }
                    }
                    when (page) {
                        is ContextPage.Exclusion -> {
                            Heading(stringResource(if (status.excluded) R.string.context_message_reinclude_title else R.string.context_message_exclude_title))
                            Text(stringResource(if (status.excluded) R.string.context_message_reinclude_desc else R.string.context_message_exclude_desc))
                            if (!status.excluded && status.exclusionHandoffs > 0) {
                                Text(stringResource(R.string.context_message_exclude_handoffs, status.exclusionHandoffs))
                            }
                            if (!status.excluded && (status.protected || status.temporary)) {
                                Text(stringResource(R.string.context_message_exclude_protection))
                            }
                            Button(enabled = canWrite, onClick = {
                                apply(status.visibilityAction)
                            }) {
                                Text(stringResource(if (status.excluded) R.string.context_message_include else R.string.context_message_exclude))
                            }
                        }
                        is ContextPage.Protect -> {
                            Heading("原文保护")
                            Text("正文保护不阻止工具裁剪。整条保护保留原本有效的预览，不展开超大归档。")
                            if (status.allows(ContextAction.PIN_BODY)) Button(enabled = canWrite, onClick = {
                                apply(if (status.bodyPinned) ContextAction.UNPIN_BODY else ContextAction.PIN_BODY)
                            }) { Text(if (status.bodyPinned) "取消正文保护" else "保护消息正文") }
                            if (status.allows(ContextAction.PIN_ALL) && status.tools.isNotEmpty()) OutlinedButton(enabled = canWrite,
                                onClick = { apply(ContextAction.PIN_ALL) }) { Text("包含工具调用和结果") }
                            if (status.protected && status.allows(ContextAction.UNPIN_ALL)) TextButton(enabled = canWrite,
                                onClick = { apply(ContextAction.UNPIN_ALL) }) { Text("取消全部保护") }
                        }
                        is ContextPage.Trim -> {
                            Heading("裁剪本条工具结果")
                            Text("仅处理本条内可回读且有收益的材料，最多 ${status.trimCount} 项。正文不变。")
                            Button(enabled = canWrite && status.allows(ContextAction.TRIM), onClick = { apply(ContextAction.TRIM) }) { Text("确认裁剪") }
                        }
                        is ContextPage.Summary -> {
                            Heading("压缩本条消息")
                            Text("生成预览会调用模型，可能产生费用。确认前不修改历史。")
                            var focus by remember { mutableStateOf("") }
                            var draft by remember { mutableStateOf(status.summary.orEmpty()) }
                            var trim by remember { mutableStateOf(status.summary == null && status.allows(ContextAction.TRIM)) }
                            Text("原文约 ${status.bodyTokens} · 工具约 ${status.tools.sumOf { it.tokens }} tokens")
                            if (status.allows(ContextAction.TRIM)) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(trim, { trim = it }); Text("同时裁剪可恢复的工具结果")
                            }
                            OutlinedTextField(focus, { focus = it }, Modifier.fillMaxWidth(), label = { Text("额外指令（可选）") })
                            Button(enabled = canWrite && status.allows(ContextAction.SUMMARY), onClick = {
                                run { draft = execute(command(ContextAction.PREVIEW, text = focus)).text }
                            }) { Text(if (draft.isEmpty()) "生成摘要" else "从原文重新生成") }
                            if (draft.isNotEmpty() || status.summary != null) {
                                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("摘要预览与编辑") }, maxLines = 12)
                                val tokens = estimateText(draft)
                                Text("约 $tokens tokens · 预计节省 ${status.bodyTokens - tokens}")
                                Button(enabled = canWrite && status.allows(ContextAction.SUMMARY) && draft.isNotBlank(),
                                    onClick = { apply(ContextAction.SUMMARY, text = draft, trim = trim) }) {
                                    Text(if (tokens >= status.bodyTokens) "无正文收益，仍应用" else "确认应用")
                                }
                            }
                        }
                        is ContextPage.Tool -> {
                            val tool = status.tools.find { it.index == page.index } ?: return@Column
                            Heading(tool.name)
                            val view = when (tool.rendition) {
                                "COMPACT_INDEX" -> "紧凑索引，参数和结果可回读"
                                "SHORT_RECORD" -> "短记录，参数和结果可回读"
                                "RESULT_REFERENCE" -> "结果引用，客户端调用仍带参数"
                                else -> representation(tool.representation)
                            }
                            Text("$view · 原件约 ${tool.tokens} tokens · ${tool.facts}")
                            when (tool.fallback) {
                                "GROUP" -> Text("并行组仅部分可收起，保留调用配对。")
                                "PROTOCOL" -> Text("当前回放边界需要保留更多协议结构。")
                                "INDEX" -> Text("可合并的读取不足，改用逐项短记录。")
                            }
                            var output by remember { mutableStateOf("") }
                            var offset by remember { mutableStateOf<Int?>(0) }
                            if (output.isNotEmpty()) SelectionContainer { Text(output) }
                            offset?.let { start -> TextButton(enabled = !running, onClick = {
                                run {
                                    val response = execute(command(ContextAction.READ, tool.index).copy(offset = start))
                                    output = response.text
                                    offset = response.nextOffset
                                }
                            }) { Text(if (start == 0) "查看上次结果" else "下一页") } }
                            if (status.allows(ContextAction.PIN_TOOL, tool.index)) FlowRow {
                                if (status.allows(ContextAction.RESTORE, tool.index)) TextButton(enabled = canWrite,
                                    onClick = { apply(ContextAction.RESTORE, tool.index) }) { Text("恢复本项") }
                                if (status.allows(ContextAction.TRIM, tool.index)) TextButton(enabled = canWrite,
                                    onClick = { apply(ContextAction.TRIM, tool.index) }) { Text("裁剪结果") }
                                if (status.allows(ContextAction.NEXT, tool.index)) TextButton(enabled = canWrite, onClick = {
                                    apply(if (tool.temporary) ContextAction.CANCEL_NEXT else ContextAction.NEXT, tool.index)
                                }) { Text(if (tool.temporary) "取消下次保留" else "下次带上") }
                                TextButton(enabled = canWrite, onClick = {
                                    apply(if (tool.pinned) ContextAction.UNPIN_TOOL else ContextAction.PIN_TOOL, tool.index)
                                }) { Text(if (tool.pinned) "取消保护" else "保护并恢复") }
                            }
                        }
                        else -> {
                            Heading("上下文详情")
                            Text(status.labels().joinToString(" · ").ifBlank { "正常提供原文" })
                            Text(if (status.excluded) stringResource(R.string.context_message_exclude_desc)
                                else "正文：${representation(status.body)} · 原文约 ${status.bodyTokens} tokens")
                            status.handoffId?.let { current ->
                                Text("原始消息仍保存在本地，交接不保证逐项保留所有事实。")
                                TextButton(onClick = { open(ContextPage.Handoff(current)) }) { Text("查看共享交接摘要") }
                                status.firstId?.takeIf { it != current }?.let { first ->
                                    TextButton(onClick = { open(ContextPage.Handoff(first)) }) { Text("首次纳入版本") }
                                }
                            }
                            status.summary?.let { text -> SelectionContainer { Text("单条摘要 · 约 ${status.summaryTokens} tokens\n$text") } }
                            FlowRow {
                                if (status.editable) TextButton(enabled = canWrite, onClick = { open(ContextPage.Exclusion(id)) }) {
                                    Text(stringResource(if (status.excluded) R.string.context_message_include else R.string.context_message_exclude))
                                }
                                if (!status.excluded) {
                                    if (status.canProtect) TextButton(onClick = { open(ContextPage.Protect(id)) }) { Text("原文保护") }
                                    if (status.allows(ContextAction.SUMMARY)) TextButton(onClick = { open(ContextPage.Summary(id)) }) {
                                        Text(if (status.summary == null) "压缩本条" else "编辑或重新生成") }
                                    if (status.canRestore) {
                                        TextButton(enabled = canWrite, onClick = { apply(ContextAction.RESTORE) }) { Text("恢复原文") }
                                    }
                                    if (status.temporary) TextButton(enabled = canWrite,
                                        onClick = { apply(ContextAction.CANCEL_NEXT) }) { Text("取消下次保留") }
                                }
                            }
                            CardGroup {
                                status.tools.forEach { tool -> item(onClick = { open(ContextPage.Tool(id, tool.index)) },
                                    supportingContent = { Text(representation(tool.representation) +
                                        (if (tool.pinned) " · 已保护" else if (tool.temporary) " · 下次保留" else "")) }) {
                                    Text("${tool.index + 1}. ${tool.name}")
                                } }
                            }
                        }
                    }
                }
            }
            TextButton(onClick = dismiss) { Text(if (running) "取消" else "关闭") }
        }
    }
}

@Composable
private fun Heading(title: String) = Text(title, style = MaterialTheme.typography.titleLarge)
