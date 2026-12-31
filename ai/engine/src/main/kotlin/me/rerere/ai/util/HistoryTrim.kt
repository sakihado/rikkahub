package me.rerere.ai.util

import me.rerere.ai.agent.advanceQuestion
import me.rerere.ai.ui.ReplayQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import kotlin.uuid.Uuid

/** 仅对实际可移出的载荷设下限（折叠整组时包含参数） */
const val MIN_TRIMMABLE_TOOL_OUTPUT_BYTES = 512L

private const val ASK_USER_TOOL_NAME = "ask_user"

/** Derived receipts keep their protocol slot, but are not separately readable originals. */
val UIMessagePart.isDerivedReceipt: Boolean
    get() = this is UIMessagePart.Tool && (toolName == "conversation_history" || toolName == "session_state" ||
        toolName == "request_compaction")

/** 单个可裁剪工具/搜索步骤的体积信息，供「裁剪历史」统计与预览使用 */
data class TrimmableStepSize(
    val messageId: Uuid,
    val messageIndex: Int,
    val partIndex: Int,
    /** 同一消息中可能有空或重复的工具 ID，与 partIndex 一起定位。 */
    val toolCallId: String,
    /** AgentLoop 中一次模型请求的步号；同一步的多个工具结果必须作为一组处理 */
    val stepIndex: Int?,
    val toolName: String,
    /** 原始输出的请求体积（归档仅含已发送的预览） */
    val bytes: Long,
    /** 裁剪替换为占位文本后可节省的净体积（字节） */
    val savedBytes: Long,
    val trimmed: Boolean,
    val foldCall: Boolean = false,
    val savedTokens: Long = 0,
    /** Already referenced outputs can still participate in an atomic fold. */
    val changes: Boolean = !trimmed,
    val compact: Boolean = false,
)

/** 当前上下文窗口内工具/搜索输出的体积汇总 */
data class HistoryTrimStats(
    /** 当前可回放的工具输入、结构、输出或引用的估算字节 */
    val activeBytes: Long,
    val steps: List<TrimmableStepSize>,
) {
    val totalCount: Int get() = steps.size
    val trimmedCount: Int get() = steps.count { it.trimmed }

    companion object {
        val Empty = HistoryTrimStats(0L, emptyList())
    }
}

fun UIMessagePart.isHistoryTrimmed(): Boolean =
    metadataAs<HistoryTrimMetadata>()?.trimmed == true

/**
 * 执行后可能留下副作用（改动文件、执行命令、写入记忆、发送通知等）的工具。
 *
 * 这类步骤的占位文本不能提示模型“重新调用工具读取”，否则模型为了确认输出会把命令再跑一遍。
 */
private val SIDE_EFFECT_TOOL_NAMES = setOf(
    "delegate_task", // starts another billed model run even when every child tool is read-only
    "workspace_shell",
    "workspace_shell_kill",
    "workspace_write_file",
    "workspace_edit_file",
    "workspace_export_file",
    "android_shell",
    "phone_use",
    "eval_javascript",
    "clipboard_tool",
    "text_to_speech",
    "calendar_create",
    "memory_write",
    "memory_str_replace",
    "memory_append",
    "memory_delete",
)

/** 该步骤对应的工具执行后是否可能留下副作用 */
fun UIMessagePart.hasSideEffectTool(): Boolean {
    val name = when (this) {
        is UIMessagePart.Tool -> toolName
        is UIMessagePart.ServerTool -> toolName
        else -> ""
    }
    // MCP 工具无法按名字判断，一律按有副作用处理
    return name in SIDE_EFFECT_TOOL_NAMES || name.startsWith("mcp__")
}

/**
 * 判断客户端工具调用输出是否允许被「裁剪历史」折叠。
 *
 * 仅对真正执行过的常规工具调用（[ToolApprovalState.Auto] / [ToolApprovalState.Approved]）生效：
 * - 排除 `ask_user` 及 [ToolApprovalState.Answered]：其输出是用户填写的回答，属于不可重新读取的对话输入，
 *   且界面上走独立问答卡片，没有恢复入口；
 * - 排除 [ToolApprovalState.Denied]：其输出是用户拒绝执行及附带的指导原因，替换成“请重新调用工具”会误导模型再次触发被拒操作。
 */
fun UIMessagePart.Tool.canTrimClientTool(): Boolean {
    if (retired || !isLocallyOwned || !isExecuted || isInterrupted || outcomeUnknown || output.any { it !is UIMessagePart.Text }) return false
    if (toolName == ASK_USER_TOOL_NAME || isDerivedReceipt) return false
    return when (approvalState) {
        ToolApprovalState.Auto,
        ToolApprovalState.Approved -> true
        ToolApprovalState.Pending,
        is ToolApprovalState.Answered,
        is ToolApprovalState.Denied -> false
    }
}

/**
 * 判断服务端工具是否允许在跨轮次时整块替换为文本占位。
 *
 * - Claude 的 `web_search` 等服务端工具结果常携带大段 `encrypted_content`，不能局部篡改，
 *   但历史已完成轮次整块替换为普通文本在协议上是合法的。
 * - Google Interactions / GenerateContent 的服务端工具可能参与签名链或体积很小，跳过处理。
 */
fun UIMessagePart.ServerTool.canTrimServerTool(): Boolean {
    if (!isFinished) return false
    val protocol = metadataAs<ServerToolMetadata>()?.protocol
    if (protocol == null && metadata?.containsKey("server_tool_protocol") == true) return false
    return protocol == null ||
        protocol == ServerToolProtocol.ANTHROPIC_MESSAGES ||
        protocol == ServerToolProtocol.OPENAI_RESPONSES
}

// Same local units as StepRequest.measure. Provider adapters normalize arguments with inputAsJson().
fun estimateTextTokens(text: String): Long {
    val ascii = text.count { it.code < 128 }
    return (ascii + 3L) / 4 + (text.length - ascii)
}

internal data class PayloadCost(val bytes: Long = 0, val tokens: Long = 0) {
    operator fun plus(other: PayloadCost) = PayloadCost(bytes + other.bytes, tokens + other.tokens)
    operator fun minus(other: PayloadCost) = PayloadCost(bytes - other.bytes, tokens - other.tokens)
}

private fun String.cost() = PayloadCost(toByteArray().size.toLong(), estimateTextTokens(this))

// Approximate the call/result envelope separately from its normalized arguments.
internal fun UIMessagePart.Tool.callCost() =
    PayloadCost(48L + toolName.toByteArray().size + toolCallId.toByteArray().size, callEnvelopeTokens()) +
        inputAsJson().toString().cost()

fun UIMessagePart.Tool.callEnvelopeTokens() = 12L + estimateTextTokens(toolName) + estimateTextTokens(toolCallId)

fun UIMessagePart.Tool.argumentTokens() = estimateTextTokens(inputAsJson().toString())

private fun UIMessagePart.ServerTool.serverCost(): PayloadCost {
    val (input, output) = replayPayload(tokensOnly = true)
    return PayloadCost(replayBytes(), estimateTextTokens(input) + estimateTextTokens(output))
}

/** No file reads: a non-text result is not recoverable in full through conversation_history. */
fun UIMessage.inspectToolPayloads(
    replay: ReplayTarget?,
    messageIndex: Int,
    tail: Boolean,
    include: (Int) -> Boolean = { true },
    allowFold: (Int) -> Boolean = { true },
    user: ReplayQuestion? = null,
    visible: UIMessage = this,
    includeSmall: Boolean = false,
): HistoryTrimStats {
    if (role != MessageRole.ASSISTANT) return HistoryTrimStats.Empty
    val prefixLimit = localResultLimit()
    val evidence = replay?.evidenceCalls(this).orEmpty()
    val folds = foldableBatches(tail) { index ->
        include(index) && (parts[index].foldRequested || allowFold(index))
    }.filter { group ->
        val marked = parts[group.first].foldRequested
        group.all { parts[it].foldRequested == marked } &&
            (marked || includeSmall || group.sumOf { (parts[it] as UIMessagePart.Tool).input.toByteArray().size.toLong() } >= MIN_TRIMMABLE_TOOL_OUTPUT_BYTES)
    }.associateBy { it.first }
    var active = 0L
    val steps = mutableListOf<TrimmableStepSize>()
    fun marker(index: Int) = parts[index].historyMarker { SIZING_REF }
    fun result(tool: UIMessagePart.Tool) = tool.output.fold(PayloadCost()) { sum, part ->
        sum + (part as UIMessagePart.Text).text.cost()
    }
    fun original(i: Int, tool: UIMessagePart.Tool, output: PayloadCost? = null): PayloadCost = if (i in evidence) {
        tool.historyEvidence(toolReference(i)).text.cost()
    } else tool.callCost() + (output ?: result(tool))
    fun referenced(i: Int, tool: UIMessagePart.Tool): PayloadCost = if (i in evidence) {
        original(i, tool.copy(output = listOf(UIMessagePart.Text(marker(i)))))
    } else tool.callCost() + marker(i).cost()
    var index = 0
    while (index < parts.size) {
        val i = index++
        if (!include(i)) continue
        val part = parts[i]
        val trimmed = part.isHistoryTrimmed()
        val group = folds[i]
        if (group != null) {
            val after = group.joinToString("\n", transform = ::marker).cost()
            val folded = part.foldRequested
            val outputs = group.map { result(parts[it] as UIMessagePart.Tool) }
            // Price the current rendition, including a previously replaced output in
            // native or downgraded evidence. A folded group is visible but earns zero.
            val before = if (folded) after else group.fold(PayloadCost()) { sum, j ->
                val call = parts[j] as UIMessagePart.Tool
                sum + if (call.isHistoryTrimmed()) referenced(j, call) else original(j, call, outputs[j - i])
            }
            val gain = before - after
            if (folded || gain.bytes > 0 && gain.tokens > 0) {
                for (j in group) {
                    val call = parts[j] as UIMessagePart.Tool
                    val share = if (j == i) gain else PayloadCost()
                    steps += TrimmableStepSize(id, messageIndex, j, call.toolCallId, call.stepIndex, call.toolName,
                        outputs[j - i].bytes, share.bytes, call.isHistoryTrimmed(), true, share.tokens, changes = !folded)
                }
                active += before.bytes
                index = group.last + 1
                continue
            }
        }
        val output: PayloadCost
        val callId: String
        val name: String
        when (part) {
            is UIMessagePart.Tool -> {
                if (i >= prefixLimit || !part.canTrimClientTool()) continue
                output = result(part)
                active += original(i, part, output).bytes - output.bytes
                callId = part.toolCallId
                name = part.toolName
            }
            is UIMessagePart.ServerTool -> {
                if (!canReferenceServer()) continue
                output = if (replay == null) part.serverCost() else {
                    // canReferenceServer guarantees exactly one server item among plain
                    // text. A summary can move that item AND invalidate its native segment.
                    val slot = if (this === visible) i else visible.parts.indexOfFirst { it is UIMessagePart.ServerTool }
                    if (slot < 0) continue
                    val projected = replay.projectMessage(visible, user) ?: continue
                    when (val sent = projected.parts.getOrNull(slot)) {
                        is UIMessagePart.ServerTool -> sent.serverCost()
                        is UIMessagePart.Text -> projected.parts.drop(visible.parts.size).fold(sent.text.cost()) { sum, extra ->
                            sum + (extra as UIMessagePart.Text).text.cost()
                        }
                        else -> continue
                    }
                }
                callId = part.toolCallId
                name = part.toolName.ifBlank { "server_tool" }
            }
            else -> continue
        }
        active += output.bytes
        if (part.foldRequested || !includeSmall && !trimmed && output.bytes < MIN_TRIMMABLE_TOOL_OUTPUT_BYTES) continue
        val gain = if (part is UIMessagePart.Tool && i in evidence) {
            original(i, part) - referenced(i, part)
        } else output - marker(i).cost()
        // A sealed server result can relieve a transport limit without saving any input tokens.
        if (!trimmed && (gain.bytes <= 0 || gain.tokens <= 0 && part !is UIMessagePart.ServerTool)) continue
        if (trimmed) active -= gain.bytes
        steps += TrimmableStepSize(id, messageIndex, i, callId, (part as? UIMessagePart.Tool)?.stepIndex,
            name, output.bytes, if (trimmed) 0 else gain.bytes, trimmed, false, if (trimmed) 0 else gain.tokens)
    }
    return HistoryTrimStats(active, steps)
}

suspend fun List<UIMessage>.inspectHistoryTrim(
    replay: ReplayTarget?,
    original: (UIMessage) -> UIMessage = { it },
    includeSmall: Boolean = false,
    allowFold: (Uuid, Int) -> Boolean = { _, _ -> true },
    include: (Uuid, Int) -> Boolean = { _, _ -> true },
): HistoryTrimStats = withContext(Dispatchers.Default) {
    val steps = mutableListOf<TrimmableStepSize>()
    var active = 0L
    var user: ReplayQuestion? = null
    this@inspectHistoryTrim.forEachIndexed { index, message ->
        user = message.advanceQuestion(user)
        if (message.role != MessageRole.ASSISTANT) return@forEachIndexed
        val stats = original(message).inspectToolPayloads(replay, index, index == this@inspectHistoryTrim.lastIndex,
            { include(message.id, it) }, { allowFold(message.id, it) }, user, visible = message, includeSmall = includeSmall)
        active += stats.activeBytes
        steps += stats.steps
    }
    HistoryTrimStats(active, steps)
}
