package me.rerere.rikkahub.data.ai

import kotlin.time.Clock
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepInput
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.ToolTermination
import me.rerere.ai.provider.collectTextGeneration
import me.rerere.ai.provider.toolTermination
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.ThinkTagParser

/** Planning and transport share the exact executor table, binding and detached target.
 * Only the client loop may consume inbox parts; handoff requests have no such callback. */
fun LocalExecutionTarget.clientRequest(
    provider: Provider<ProviderSetting>,
    messages: List<UIMessage>,
    executors: List<Tool>,
    retry: RetryPolicy,
    current: () -> Boolean,
    validate: suspend () -> Unit,
) = AgentRequest(
    provider = provider, providerSetting = setting, messages = messages, tools = executors,
    stream = stream, retry = retry,
    checkBinding = {
        validate()
        check(current()) { "Conversation environment changed" }
    },
)

/** Supplemental input belongs only to the compiler, not to maintenance's source history.
 * Reuse the selected StepInput for a rejected step; never ask the inbox twice. */
fun clientSteps(
    media: GeneratedMediaSaver,
    notices: suspend () -> List<UIMessagePart>,
    prepare: suspend (List<UIMessage>, StepRequest?, StepInput?) -> StepRequest,
) = ChatStepHooks(media, notices, prepareOriginal = { input, rejected ->
    prepare(input.history, rejected, input)
}) { history, rejected -> prepare(history, rejected, null) }

suspend fun LocalExecutionTarget.summaryAttempt(
    step: StepRequest,
    retry: RetryPolicy,
    validate: () -> Unit,
    provider: () -> Provider<ProviderSetting>,
): TextGenerationResult = withRetry(retry) {
    validate()
    withContext(GenerationBinding { validate() }) {
        provider().generateCompression(setting, step, stream)
    }
}

/** Only a complete text turn may replace history. Missing reasons on compatible gateways
 * are not an explicit non-completion. A complete tool declaration still needs continuation. */
fun isIncompleteHandoff(reason: String?, protocol: ProviderProtocol? = null): Boolean {
    val end = reason?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return false
    if (end in setOf("tool_calls", "tool_use", "function_call", "requires_action")) return true
    if (end == "stop_sequence" && (protocol == null || protocol == ProviderProtocol.CLAUDE_MESSAGES)) return false
    return if (protocol != null) protocol.toolTermination(end) != ToolTermination.COMPLETE
    else ProviderProtocol.entries.none { it.toolTermination(end) == ToolTermination.COMPLETE }
}

/** 兼容只支持流式的 OpenAI 网关；预览仍只交付完整结果，不向会话写入增量。 */
suspend fun <T : ProviderSetting> Provider<T>.generateCompression(
    providerSetting: T,
    step: StepRequest,
    streamOutput: Boolean,
): TextGenerationResult = if (streamOutput && ProviderCapabilities.resolve(providerSetting, step.params.model).openAiHandoff) {
    streamText(providerSetting, step.messages, step.params).collectTextGeneration(step.params.model)
} else {
    generateText(providerSetting, step.messages, step.params)
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
fun UIMessage.compressionSummaryOrNull(): String? {
    if (parts.any { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }) return null
    return ThinkTagParser.parse(this, 0, Clock.System.now(), finished = true)
        .toText()
        .trim()
        .takeIf(String::isNotBlank)
}
