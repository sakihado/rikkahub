package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.collectTextGeneration
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.inputCapacity
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.context.requireAvailableInput
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.subagent.bindDelegation
import me.rerere.rikkahub.data.ai.subagent.childFiles
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.accessKey
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.transformers.ImageOcr
import me.rerere.rikkahub.data.ai.transformers.RemoteEnvironmentCache
import me.rerere.rikkahub.data.ai.transformers.ThinkTagParser
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentReader
import me.rerere.rikkahub.data.ai.transformers.renderBook
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ConversationOptions

private const val TAG = "ChatRequestFactory"
private const val COMPRESSION_MAX_TOKENS = 4096
private val HANDOFF_RESERVED_KEYS = setOf(
    "tools", "tool_choice", "toolchoice", "toolconfig", "functions", "function_call", "parallel_tool_calls",
    "max_tokens", "max_completion_tokens", "max_output_tokens", "messages", "input", "contents",
    "stream", "stream_options",
)

internal fun isIncompleteHandoff(reason: String?): Boolean {
    val stop = reason?.lowercase() ?: return false
    return stop.startsWith("incomplete") || stop in setOf(
        "length", "max_tokens", "max_output_tokens", "model_context_window_exceeded", "content_filter", "safety",
    )
}

internal fun compressionBindingCurrent(
    scope: LocalTurnScope,
    snapshot: Conversation,
    settings: Settings,
    current: Conversation,
    model: Model,
): Boolean = scope.requestCurrent(settings, current) &&
    current.messageNodes == snapshot.messageNodes && current.contextState == snapshot.contextState &&
    current.config?.searchMode == snapshot.config?.searchMode &&
    settings.localTarget(current, stream = false)?.model == model

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩请求共享模型、会话 ID 和基础助手配置，但压缩请求使用独立的无工具构造路径，
 * 避免普通工具定义和动态输入转换破坏摘要请求的可靠性。
 */
class ChatTurnContext internal constructor(
    val settings: Settings,
    internal val target: LocalExecutionTarget,
    internal val inputSource: Conversation,
    internal val compiler: PromptCompiler?,
    internal val scope: LocalTurnScope,
    internal val bindingIsCurrent: () -> Boolean,
    val tools: List<Tool>,
    val options: ConversationOptions? = null,
    internal val workspaceCurrent: suspend () -> Boolean = { bindingIsCurrent() },
    internal val strictInputLimit: () -> Int? = { inputSource.contextState.policy.strictInputTokens },
    internal val compressionAllowed: () -> Boolean = { inputSource.contextState.policy.enabled },
) {
    val conversationId get() = inputSource.id
    val assistant get() = scope.assistant
    val model get() = target.model
    val providerSetting get() = target.setting
    internal val requestHeaders get() = target.requestHeaders(assistant)

    internal fun executorTools(excluded: Set<String>) = tools.filterNot {
        it.name in excluded || (it.delegation != null && excluded.isNotEmpty())
    }.sortedBy { it.name }

    internal fun resumeTarget(executors: List<Tool>) = ResumeTarget(
        providerSetting.executionSource(model, requestHeaders), executors,
    )
}

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    filesManager: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
) {
    private val mediaSaver = GeneratedMediaSaver(filesManager)
    private val remoteEnvironments = RemoteEnvironmentCache()

    internal suspend fun options(settings: Settings, chat: Conversation, switchable: Boolean) =
        chatToolFactory.options(settings, chat, switchable)

    /** Resolve the normal table once. Compression never probes workspaces or opens tools. */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        forCompression: Boolean = false,
        live: () -> Pair<Settings, Conversation> = { settings to conversation },
        regenerateNodeId: Uuid? = null,
        replyId: () -> Uuid? = { null },
        allowDelegation: Boolean = false,
    ): ChatTurnContext {
        val scope = LocalTurnScope(settings, conversation)
        val assistant = scope.assistant
        val target = settings.requireChatTarget(conversation)
        val model = target.model
        val capabilities = target.capabilities
        val options = if (forCompression) null else chatToolFactory.options(
            settings, conversation, false, executing = true, executionTarget = target,
        )
        return ChatTurnContext(
            settings = settings,
            scope = scope,
            bindingIsCurrent = {
                val (latest, current) = live()
                if (options == null) compressionBindingCurrent(scope, conversation, latest, current, model)
                else scope.requestCurrent(latest, current, checkSearch = options.exposed.search != SearchMode.OFF)
            },
            strictInputLimit = { live().second.contextState.policy.strictInputTokens },
            // Idle actions have their own snapshot authorization. Running handoffs require live opt-in.
            compressionAllowed = { forCompression || live().second.contextState.policy.enabled },
            workspaceCurrent = {
                val expected = options?.environment?.workspaceKey
                expected != null && scope.choices.workspaceId?.let { workspaceRepository.getById(it.toString())?.accessKey() } == expected &&
                    live().let { (s, c) -> scope.isCurrent(s, c) } && (!options.exposed.host || chatToolFactory.hostReady)
            },
            target = target,
            inputSource = conversation,
            compiler = if (forCompression) null else PromptCompiler(
                prompt = SystemPromptVariables.capture(assistant, model, settings.displaySetting.userNickname)
                    .resolve(assistant, conversation.activeCustomSystemPrompt, scope.projectPrompt),
                memory = scope.memoryId?.let { buildMemoryPrompt(memoryRepository.getFiles(it)) },
                reminderMinutes = assistant.timeReminderIntervalMinutes.takeIf { assistant.enableTimeReminder },
                attachments = TurnAttachments(
                    capabilities = capabilities,
                    render = context::renderBook,
                    ocr = ImageOcr(settings, providerManager, usageRecorder) { live().first }::read,
                ),
            ),
            options = options,
            tools = if (options == null || !options.exposed.functions) emptyList() else chatToolFactory.createTools(
                currentHistory = {
                    val id = replyId()
                    scope.currentHistory(live, regenerateNodeId, id) to id
                },
                currentHandoff = {
                    scope.handoff(live, regenerateNodeId, replyId) { id, host ->
                        workspaceRepository.getById(id.toString())
                            ?.takeIf { it.accessKey() == options.environment.workspaceKey && options.environment.workspaceReady }
                            ?.let { workspaceRepository.layoutOf(it, host && options.exposed.host && !it.isSsh()) }
                    }
                },
                settings = settings,
                scope = scope,
                options = options,
                conversationId = conversation.id,
                live = live,
            ).let { tools ->
                val delegate = if (allowDelegation && options.exposed.local.any { it is LocalToolOption.Subagents }) {
                    bindDelegation(
                        settings, conversation, tools,
                        loadWorkspace = { id -> workspaceRepository.getById(id)?.takeIf { it.accessKey() == options.environment.workspaceKey } },
                        openFiles = { workspace, current -> workspaceRepository.childFiles(workspace, scope.cwd, current) },
                        live = live, scope = scope,
                    ) { setting ->
                        usageRecorder.wrap(
                            providerManager.getProviderByType(setting),
                            UsageTag(UsageSource.SUBAGENT, assistant.id, conversation.id),
                        )
                    }
                } else null
                if (delegate == null) tools else tools + delegate
            },
        )
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     */
    internal fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        prepareContext: suspend (List<UIMessage>, StepRequest?, suspend (ContextProjection) -> PreparedModelRequest) -> StepRequest,
        executorTools: List<Tool>,
    ): Pair<AgentRequest, AgentHooks> {
        val environments = WorkspaceEnvironmentReader(remoteEnvironments)
        var includesWorkspace = false
        var estimatedInput: Int? = null
        val request = turn.agentRequest(providerManager, usageRecorder, messages, executorTools) {
            estimatedInput?.let { requireAvailableInput(it, turn.strictInputLimit()) }
            check(!includesWorkspace || turn.workspaceCurrent()) { "Conversation environment changed" }
        }
        val params = turn.chatParams(executorTools)
        val compiler = checkNotNull(turn.compiler)
        val hooks = ChatStepHooks(mediaSaver, takePendingParts) { history, rejected ->
            Log.i(TAG, "prepareStep: ${turn.model.id}")
            val snapshot = turn.scope.choices.workspaceId?.takeIf {
                turn.options?.environment?.workspaceReady == true && turn.workspaceCurrent()
            }?.let { id ->
                environments.capture(workspaceRepository, id.toString(), turn.scope.cwd, turn.options?.exposed?.host == true)
            }
            includesWorkspace = snapshot != null
            check(turn.bindingIsCurrent()) { "Conversation environment changed" }
            try {
                prepareContext(history, rejected) { projection ->
                    compiler.compile(projection, params, snapshot) { processingStatus.value = it }
                        .measure(turn.providerSetting, trackPrefix = true)
                }.also {
                    estimatedInput = it.estimatedInput
                    // Attachment processing and context maintenance can suspend after the snapshot was read.
                    check(turn.bindingIsCurrent() && (snapshot == null || turn.workspaceCurrent())) { "Conversation environment changed" }
                }
            } finally {
                processingStatus.value = null
            }
        }
        return request to hooks
    }

    /**
     * 生成内部工作状态 handoff。
     *
     * 该请求使用独立的无工具构造路径。历史范围由调用方明确选择，不能在这里再次按消息数量静默丢弃。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        trace: (String, Int) -> Unit = { _, _ -> },
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt, trace) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        trace: (String, Int) -> Unit = { _, _ -> },
    ): String {
        val prepared = buildCompressionStep(turn, messages, compressPrompt)
        trace("handoff_input", prepared.budget.inputTokens)
        prepared.budget.requireFits()
        fun checkBinding() {
            check(turn.bindingIsCurrent() && turn.compressionAllowed()) { "Compression authorization changed" }
            requireAvailableInput(prepared.budget.inputTokens, turn.strictInputLimit())
        }
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            checkBinding()
            withContext(GenerationBinding(::checkBinding)) {
                usageRecorder.wrap(
                    providerManager.getProviderByType(turn.providerSetting),
                    UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
                ).generateCompression(turn.providerSetting, prepared.step, turn.target.stream)
            }
        }
        if (isIncompleteHandoff(result.finishReason)) {
            throw me.rerere.rikkahub.data.ai.context.ContextStateException(
                "INCOMPLETE_HANDOFF",
                "Incomplete handoff: ${result.finishReason}",
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: throw me.rerere.rikkahub.data.ai.context.ContextStateException(
                "HANDOFF_TOOL_CALL_REJECTED",
                context.getString(R.string.chat_page_compress_tool_call_response),
            )
        trace("handoff_output", me.rerere.rikkahub.data.ai.context.estimateText(summary).toInt())
        return summary.ifBlank {
            throw me.rerere.rikkahub.data.ai.context.ContextStateException("EMPTY_HANDOFF", "Failed to generate compressed summary")
        }
    }

    /**
     * 构造内部压缩请求。
     *
     * 这里故意不复用普通聊天编译器：普通请求会注册工具、做工作区提醒、文档解析、OCR，
     * 这些行为会让摘要请求变得不确定，甚至让模型发起工具调用。压缩只保留安全的历史裁剪、附件省略和最终体积检查。
     */
    private suspend fun buildCompressionStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): PreparedModelRequest {
        return prepareCompressionStep(
            compressionMessages(messages, compressPrompt), turn.assistant, turn.model, turn.providerSetting, turn.conversationId,
            turn.strictInputLimit(),
        )
    }
}

/** The chat dispatch boundary: resolve the adapter and attribute each transport attempt to
 * the same immutable target used by the compiler and the resume guard. */
internal fun ChatTurnContext.agentRequest(
    manager: ProviderManager,
    recorder: UsageRecorder,
    messages: List<UIMessage>,
    executors: List<Tool>,
    validateInput: suspend () -> Unit,
) = AgentRequest(
    provider = recorder.wrap(
        manager.getProviderByType(providerSetting),
        UsageTag(UsageSource.CHAT, assistant.id, conversationId),
    ),
    providerSetting = providerSetting,
    messages = messages,
    tools = executors,
    stream = target.stream,
    retry = settings.retryPolicy(),
    checkBinding = {
        validateInput()
        check(bindingIsCurrent()) { "Conversation environment changed" }
    },
)

internal fun ChatTurnContext.chatParams(stepTools: List<Tool>): TextGenerationParams {
    val native = if (options?.exposed?.search == SearchMode.BUILT_IN) model.tools + BuiltInTools.Search else model.tools
    return TextGenerationParams(
        model = model,
        temperature = assistant.temperature,
        topP = assistant.topP,
        maxTokens = assistant.maxTokens,
        tools = stepTools,
        builtInTools = target.capabilities.allowedBuiltIns(native, stepTools.isNotEmpty()),
        reasoningLevel = scope.choices.reasoning,
        customHeaders = requestHeaders,
        customBody = buildList {
            addAll(assistant.customBodies)
            addAll(model.customBodies)
        },
        sessionId = conversationId.toString(),
    )
}

/** Shared by planning and dispatch. No chat tools, OCR, workspace reminders or attachment parsing. */
internal fun compressionMessages(messages: List<UIMessage>, prompt: String): List<UIMessage> {
    val system = "Generate an internal context handoff using only the supplied history. " +
        "Do not call tools or answer the old requests. Follow the final handoff instructions."
    return buildList {
        add(UIMessage.system(system).copy(isSynthetic = true))
        val refs = mutableListOf<String>()
        for (source in messages) {
            val message = source.withoutUncommittedPreview()
            // A recall is a copy, not independent evidence. Don't roll other stages, search results
            // or their quoted instructions into this summary. Keep the original call/result pair.
            val parts = message.parts.map { part ->
                when {
                    part !is UIMessagePart.Tool || !part.isLocallyOwned || !part.isExecuted -> part
                    part.toolName == "conversation_history" -> part.copy(
                        output = listOf(UIMessagePart.Text("[Earlier history lookup; copied evidence omitted.]")),
                    )
                    part.isSessionTool || part.isHistoryTrimmed() -> part
                    else -> {
                        refs += "${part.toolName} ${historyRef(message.id, part)}"
                        part
                    }
                }
            }
            add(message.copy(parts = parts))
        }
        val legend = if (refs.isEmpty()) "" else "Original tool refs in call order (excluding lookups and markers):\n" +
            refs.joinToString("\n") + "\n\n"
        add(UIMessage.user(legend + prompt))
    }.requestHistory().expandNotices()
}

internal fun Model.compressionReserve(): Int = inputCapacity().window
    ?.let { minOf(COMPRESSION_MAX_TOKENS, (it / 4).coerceAtLeast(1)) } ?: COMPRESSION_MAX_TOKENS

/** 摘要的本地预留与服务端输出上限分开：部分 OpenAI 兼容网关拒绝聊天请求中本来没有的上限字段。 */
internal suspend fun prepareCompressionStep(
    messages: List<UIMessage>,
    assistant: Assistant,
    model: Model,
    provider: ProviderSetting,
    conversationId: Uuid,
    strictInputTokens: Int? = null,
): PreparedModelRequest {
    val reserve = model.compressionReserve()
    val params = TextGenerationParams(
        model = model.copy(tools = emptySet()),
        temperature = assistant.temperature,
        topP = assistant.topP,
        maxTokens = if (ProviderCapabilities.resolve(provider, model).openAiHandoff) {
            assistant.maxTokens?.takeIf { it > 0 }?.coerceAtMost(reserve)
        } else {
            reserve
        },
        // OFF 会显式发送部分推理模型不支持的 effort=none。
        reasoningLevel = ReasoningLevel.AUTO,
        customHeaders = assistant.customHeaders + model.customHeaders,
        customBody = (assistant.customBodies + model.customBodies).filterNot { it.key.lowercase() in HANDOFF_RESERVED_KEYS },
        sessionId = conversationId.toString(),
    )
    return StepRequest(messages, params).measure(provider, outputReserve = reserve, strictInputTokens = strictInputTokens)
}

/** 兼容只支持流式的 OpenAI 网关；预览仍只交付完整结果，不向会话写入增量。 */
internal suspend fun <T : ProviderSetting> Provider<T>.generateCompression(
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
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (parts.any { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }) return null
    return ThinkTagParser.parse(this, 0, Clock.System.now(), finished = true)
        .toText()
        .trim()
        .takeIf(String::isNotBlank)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE
