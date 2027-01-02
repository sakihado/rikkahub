package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.db.entity.isSsh
import android.content.Context
import android.util.Log
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.LocalInvocation
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepInput
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.ToolTermination
import me.rerere.ai.provider.collectTextGeneration
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.provider.toolTermination
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.AttemptPrices
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.TargetQuote
import me.rerere.rikkahub.data.ai.context.measurement
import me.rerere.rikkahub.data.ai.context.projectTools
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.subagent.bindDelegation
import me.rerere.rikkahub.data.ai.subagent.childFiles
import me.rerere.rikkahub.data.ai.subagent.childWorkspace
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.accessKey
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.transformers.ImageOcr
import me.rerere.rikkahub.data.ai.transformers.RemoteEnvironmentCache
import me.rerere.rikkahub.data.ai.transformers.ThinkTagParser
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentReader
import me.rerere.rikkahub.data.ai.transformers.renderBook
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ConversationOptions

private const val TAG = "ChatRequestFactory"

internal fun ContextProjection.forStep(input: StepInput?): ContextProjection =
    if (input == null) this else copy(messages = input.project(messages))

/** Only a complete text turn may replace history. Missing reasons on compatible gateways
 * are not an explicit non-completion. A complete tool declaration still needs continuation. */
internal fun isIncompleteHandoff(reason: String?, protocol: ProviderProtocol? = null): Boolean {
    val end = reason?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return false
    if (end in setOf("tool_calls", "tool_use", "function_call", "requires_action")) return true
    if (end == "stop_sequence" && (protocol == null || protocol == ProviderProtocol.CLAUDE_MESSAGES)) return false
    return if (protocol != null) protocol.toolTermination(end) != ToolTermination.COMPLETE
    else ProviderProtocol.entries.none { it.toolTermination(end) == ToolTermination.COMPLETE }
}

internal fun compressionBindingCurrent(
    scope: LocalTurnScope,
    snapshot: Conversation,
    resources: LocalResources,
    current: Conversation,
    expectedState: ConversationContext = snapshot.contextState,
): Boolean = scope.requestCurrent(resources, current) &&
    current.messageNodes == snapshot.messageNodes && current.contextState == expectedState &&
    current.config?.searchMode == snapshot.config?.searchMode &&
    current.config?.role == snapshot.config?.role && current.config?.modelChoice == snapshot.config?.modelChoice &&
    resources.target?.model == scope.binding.target.model

/** Admission is live during preparation, not just when sending the main prompt. All callers
 * of live() (including OCR and automatic handoff) share it. A successful first main dispatch
 * hands the remaining steps to the target's ordinary turn binding. */
internal class PendingTurnStart(
    private val workspaceKey: String?,
    private val authorize: (Conversation, LocalResources, Conversation) -> Unit,
) {
    @Volatile private var started = false

    fun bind(opening: Conversation, resources: LocalResources, read: LiveTurn): LiveTurn {
        authorize(opening, resources, opening)
        return {
            read().also { (latest, current) -> if (!started) authorize(opening, latest, current) }
        }
    }

    suspend fun checkEnvironment(turn: ChatTurnContext) {
        if (started) return
        if (workspaceKey != null) {
            val environment = checkNotNull(turn.options).environment
            check(environment.workspaceReady && environment.workspaceKey == workspaceKey && turn.workspaceCurrent())
        }
        check(turn.bindingIsCurrent()) { "Conversation environment changed" }
    }

    suspend fun start(turn: ChatTurnContext) {
        checkEnvironment(turn)
        started = true
    }
}

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩请求共享模型、会话 ID 和基础助手配置，但压缩请求使用独立的无工具构造路径，
 * 避免普通工具定义和动态输入转换破坏摘要请求的可靠性。
 */
class ChatTurnContext internal constructor(
    internal val retry: RetryPolicy,
    internal val inputSource: Conversation,
    internal val compiler: PromptCompiler?,
    internal val scope: LocalTurnScope,
    bindingIsCurrent: (ConversationContext) -> Boolean,
    val tools: List<Tool>,
    val options: ConversationOptions? = null,
    internal val workspaceCurrent: suspend () -> Boolean = { bindingIsCurrent(inputSource.contextState) },
    internal val strictInputLimit: () -> Int? = { inputSource.contextState.policy.strictInputTokens },
    internal val compressionAllowed: () -> Boolean = { inputSource.contextState.policy.canHandoff },
    internal val meter: RequestMeter = AppRequestMeter,
    quote: TargetQuote? = null,
    internal val pendingStart: PendingTurnStart? = null,
) {
    // No app-side verified rate source yet. Never substitute a model registry or a user limit.
    internal val rates = quote?.forTarget(scope.binding.target)
    internal val chatPrices = AttemptPrices(rates)
    internal val summaryPrices = AttemptPrices(rates)
    private val checkBinding = bindingIsCurrent

    /** Only our acknowledged reservation or final write can advance the confirmed context. */
    internal fun bindingIsCurrent(confirmed: ConversationContext? = null) = checkBinding(confirmed ?: inputSource.contextState)

    val conversationId get() = inputSource.id
    internal val target get() = scope.binding.target
    val role get() = scope.binding.role
    val model get() = target.model
    val providerSetting get() = target.setting

    internal fun executorTools(excluded: Set<String>) = tools.filterNot {
        it.name in excluded || (it.delegation != null && excluded.isNotEmpty())
    }.sortedBy { it.name }

    internal fun resumeTarget(executors: List<Tool>) = ResumeTarget(
        target.source, executors,
    )
}

/** No tool discovery, OCR, memory or workspace probing, including for a single-message preview. */
internal fun TurnInputs.compressionContext(
    conversation: Conversation,
    meter: RequestMeter = AppRequestMeter,
    live: LiveTurn,
): ChatTurnContext {
    val scope = LocalTurnScope(resources, conversation)
    return ChatTurnContext(
        retry, conversation, null, scope,
        bindingIsCurrent = { expected ->
            val (latest, current) = live()
            compressionBindingCurrent(scope, conversation, latest, current, expected)
        },
        tools = emptyList(), compressionAllowed = { true },
        strictInputLimit = { live().second.contextState.policy.strictInputTokens },
        meter = meter,
        quote = quote,
    )
}

/** Android storage, workspace and tool discovery. Request binding, compilation and dispatch
 * stay in the factory, including when the host has no workspace or installed tools. */
internal interface ChatRequestHost {
    val context: Context
    val workspaces: WorkspaceRepository
    val hostReady: Boolean
    val media: GeneratedMediaSaver
    suspend fun memory(id: String): String
    suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean): ConversationOptions
    suspend fun tools(
        resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
        live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
    ): List<Tool>
}

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory internal constructor(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    internal val requestMeter: RequestMeter,
    private val host: ChatRequestHost,
) {
    constructor(
        context: Context, providerManager: ProviderManager, usageRecorder: UsageRecorder,
        chatToolFactory: ChatToolFactory, memoryRepository: MemoryRepository, filesManager: FilesManager,
        workspaceRepository: WorkspaceRepository, requestMeter: RequestMeter = AppRequestMeter,
    ) : this(providerManager, usageRecorder, requestMeter, object : ChatRequestHost {
        override val context = context
        override val workspaces = workspaceRepository
        override val hostReady get() = chatToolFactory.hostReady
        override val media = GeneratedMediaSaver(filesManager)
        override suspend fun memory(id: String) = buildMemoryPrompt(memoryRepository.getFiles(id))
        override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
            chatToolFactory.options(inputs, chat, switchable, executing)
        override suspend fun tools(
            resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
            live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
        ) = chatToolFactory.createTools(resources, scope, options, conversationId, live, currentHandoff, currentHistory)
    })

    private val workspaceRepository get() = host.workspaces
    private val remoteEnvironments = RemoteEnvironmentCache()

    internal suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean) =
        host.options(inputs, chat, switchable, executing = false)

    /** Resolve the normal table once. Idle compression uses compressionContext instead. */
    internal suspend fun createContext(
        inputs: TurnInputs,
        conversation: Conversation,
        live: LiveTurn,
        regenerateNodeId: Uuid? = null,
        replyId: () -> Uuid? = { null },
        allowDelegation: Boolean = false,
        searchOnly: Boolean = false,
        ownsSearch: (LocalInvocation, String, ExecutionSource) -> Boolean = { _, _, _ -> false },
        pendingStart: PendingTurnStart? = null,
    ): ChatTurnContext {
        val resources = inputs.resources
        val boundLive = pendingStart?.bind(conversation, resources, live) ?: live
        val scope = LocalTurnScope(resources, conversation)
        val role = scope.binding.role
        val capabilities = scope.binding.target.capabilities
        val options = host.options(LocalOptions(resources, emptyMap(), false, searchOnly), conversation, false, executing = !searchOnly)
        return ChatTurnContext(
            retry = inputs.retry,
            pendingStart = pendingStart,
            quote = inputs.quote,
            scope = scope,
            bindingIsCurrent = {
                val (latest, current) = boundLive()
                scope.requestCurrent(latest, current, checkSearch = options.exposed.search != SearchMode.OFF)
            },
            strictInputLimit = { boundLive().second.contextState.policy.strictInputTokens },
            compressionAllowed = { boundLive().second.contextState.policy.canHandoff },
            workspaceCurrent = {
                val expected = options.environment.workspaceKey
                expected != null && scope.choices.workspaceId?.let { workspaceRepository.getById(it.toString())?.accessKey() } == expected &&
                    boundLive().let { (s, c) -> scope.isCurrent(s, c) } && (!options.exposed.host || host.hostReady)
            },
            inputSource = conversation,
            compiler = PromptCompiler(
                prompt = scope.systemPrompt(inputs.nickname),
                memory = scope.memoryId?.let { host.memory(it) },
                reminderMinutes = role.timeReminderIntervalMinutes.takeIf { role.enableTimeReminder },
                attachments = TurnAttachments(
                    capabilities = capabilities,
                    render = { document, file, spec, progress -> host.context.renderBook(document, file, spec, progress) },
                    ocr = ImageOcr(resources.ocr, inputs.ocrPrompt, providerManager, usageRecorder) {
                        val (latest, current) = boundLive()
                        latest.ocr.takeIf { scope.requestCurrent(latest, current) }
                    }::read,
                    mediaRevision = requestMeter.files::mediaRevision,
                ),
            ),
            options = options,
            meter = requestMeter,
            tools = if (!options.exposed.functions) emptyList() else host.tools(
                currentHistory = {
                    val id = replyId()
                    scope.currentHistory(boundLive, regenerateNodeId, id) to id
                },
                currentHandoff = {
                    scope.handoff(boundLive, regenerateNodeId, replyId) { id, host ->
                        workspaceRepository.getById(id.toString())
                            ?.takeIf { it.accessKey() == options.environment.workspaceKey && options.environment.workspaceReady }
                            ?.let { workspaceRepository.layoutOf(it, host && options.exposed.host && !it.isSsh()) }
                    }
                },
                resources = resources,
                scope = scope,
                options = options,
                conversationId = conversation.id,
                live = boundLive,
            ).let { tools ->
                val delegate = if (allowDelegation && options.exposed.local.any { it is LocalToolOption.Subagents }) {
                    bindDelegation(
                        resources, conversation, tools,
                        loadWorkspace = { id ->
                            workspaceRepository.getById(id)?.takeIf { it.accessKey() == options.environment.workspaceKey }
                                ?.let { workspace -> workspace.childWorkspace { workspaceRepository.childFiles(workspace, scope.cwd, it) } }
                        },
                        live = boundLive, scope = scope,
                        requestMeter = requestMeter,
                    ) { setting ->
                        usageRecorder.wrap(
                            providerManager.getProviderByType(setting),
                            UsageTag(UsageSource.SUBAGENT, conversation.assistantId, conversation.id),
                        )
                    }
                } else null
                // The proxy is never a base function or a grant to ChildAccess.
                val base = if (delegate == null) tools else tools + delegate
                if (!options.resolution.separate) base else base + modelSearchTool(
                    scope, conversation, boundLive, ownsSearch, providerManager, usageRecorder, requestMeter,
                )
            },
        ).also { pendingStart?.checkEnvironment(it) }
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
        validateBudget: () -> Unit,
    ): Pair<AgentRequest, AgentHooks> {
        val environments = WorkspaceEnvironmentReader(remoteEnvironments)
        var includesWorkspace = false
        val request = turn.agentRequest(providerManager, usageRecorder, messages, executorTools) {
            validateBudget()
            check(!includesWorkspace || turn.workspaceCurrent()) { "Conversation environment changed" }
            turn.pendingStart?.start(turn)
        }
        val params = turn.chatParams(executorTools)
        val compiler = checkNotNull(turn.compiler)
        suspend fun prepare(
            history: List<UIMessage>, rejected: StepRequest?, input: StepInput? = null,
        ): StepRequest {
            turn.pendingStart?.checkEnvironment(turn)
            val snapshot = turn.scope.choices.workspaceId?.takeIf {
                turn.options?.environment?.workspaceReady == true && turn.workspaceCurrent()
            }?.let { id ->
                environments.capture(workspaceRepository, id.toString(), turn.scope.cwd, turn.options?.exposed?.host == true)
            }
            includesWorkspace = snapshot != null
            check(turn.bindingIsCurrent()) { "Conversation environment changed" }
            try {
                val project = compiler.preparation(turn.providerSetting, params, snapshot, turn.meter) {
                    processingStatus.value = it
                }
                // Supplement text and attachments participate in every main projection and measurement,
                // but never in the separate summary/recall source or durable maintenance state.
                return prepareContext(history, rejected) { projection ->
                    project(projection.forStep(input))
                }.also {
                    // Attachment processing and context maintenance can suspend after the snapshot was read.
                    check(turn.bindingIsCurrent() && (snapshot == null || turn.workspaceCurrent())) { "Conversation environment changed" }
                }
            } finally {
                processingStatus.value = null
            }
        }
        val hooks = ChatStepHooks(host.media, takePendingParts, prepareOriginal = { input, rejected ->
            prepare(input.history, rejected, input)
        }) { history, rejected -> prepare(history, rejected) }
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
        reserved: ConversationContext? = null,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt, trace, reserved) }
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
        trace: (String, Int) -> Unit,
        reserved: ConversationContext?,
    ): String {
        val result = turn.dispatchCompression(messages, compressPrompt, trace, reserved) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.inputSource.assistantId, turn.conversationId),
                turn.summaryPrices, turn.scope::research,
            )
        }
        val summary = result.requireHandoff(turn.providerSetting) {
            host.context.getString(R.string.chat_page_compress_tool_call_response)
        }
        trace("handoff_output", me.rerere.rikkahub.data.ai.context.estimateText(summary).toInt())
        return summary
    }
}

/** Reject after usage accounting and outside network retry. Only this complete result can replace evidence. */
internal fun TextGenerationResult.requireHandoff(route: ProviderSetting, invalidTool: () -> String): String {
    if (isIncompleteHandoff(finishReason, route.requestProtocol())) {
        throw ContextStateException("INCOMPLETE_HANDOFF", "Incomplete handoff: $finishReason")
    }
    val text = message.compressionSummaryOrNull()
        ?: throw ContextStateException("HANDOFF_TOOL_CALL_REJECTED", invalidTool())
    return text.ifBlank { throw ContextStateException("EMPTY_HANDOFF", "Failed to generate compressed summary") }
}

/** Shared by idle summary previews, confirmed handoffs and automatic maintenance. */
internal suspend fun ChatTurnContext.dispatchCompression(
    messages: List<UIMessage>,
    prompt: String,
    trace: (String, Int) -> Unit = { _, _ -> },
    reserved: ConversationContext? = null,
    provider: () -> Provider<ProviderSetting>,
): TextGenerationResult {
    // A caller may supply committed parts directly, without a ContextHistory projection.
    val allowed = messages.map(scope.binding.access::projectTools)
    val prepared = meter.prepareCompressionStep(
        compressionMessages(allowed, prompt), scope.binding.params(), providerSetting, strictInputLimit(),
    )
    trace("handoff_input", prepared.budget.inputTokens)
    scope.research?.record { ResearchEvent.Summary(prepared.budget.measurement()) }
    prepared.budget.requireFits()
    fun checkBinding() {
        check(bindingIsCurrent(reserved) && compressionAllowed()) { "Compression authorization changed" }
        prepared.budget.requireDispatch(meter.files, strictInputLimit())
    }
    return withRetry(
        policy = retry,
        onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
    ) {
        checkBinding()
        withContext(GenerationBinding(::checkBinding)) {
            provider().generateCompression(providerSetting, prepared.step, target.stream)
        }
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
        UsageTag(UsageSource.CHAT, inputSource.assistantId, conversationId),
        chatPrices, scope::research,
    ),
    providerSetting = providerSetting,
    messages = messages,
    tools = executors,
    stream = target.stream,
    retry = retry,
    checkBinding = {
        validateInput()
        check(bindingIsCurrent()) { "Conversation environment changed" }
    },
)

internal fun ChatTurnContext.chatParams(stepTools: List<Tool>) =
    scope.binding.params(stepTools, options?.resolution)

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
            val parts = message.parts.mapIndexed { index, part ->
                when {
                    part !is UIMessagePart.Tool || !part.isLocallyOwned || !part.isExecuted -> part
                    part.toolName == "conversation_history" -> part.copy(
                        output = listOf(UIMessagePart.Text("[Earlier history lookup; copied evidence omitted.]")),
                    )
                    part.isSessionTool || part.isHistoryTrimmed() -> part
                    else -> {
                        refs += "${part.toolName} ${message.historyRef(index)}"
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
