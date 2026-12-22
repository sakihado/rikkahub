package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.collectTextGeneration
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.buildVisualBookPageTool
import me.rerere.rikkahub.data.ai.transformers.AttachmentOmitTransformer
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.VisualTextPdfConverter
import me.rerere.rikkahub.data.ai.transformers.buildVisualBookParts
import me.rerere.rikkahub.data.ai.transformers.isVisualBookCandidateFormat
import me.rerere.rikkahub.data.ai.transformers.resolveVisualBookSpec
import me.rerere.rikkahub.data.ai.transformers.shouldUseVisualTextPdf
import me.rerere.rikkahub.data.ai.transformers.HistoryTrimTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import kotlin.time.Clock
import kotlin.uuid.Uuid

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

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩请求共享模型、会话 ID 和基础助手配置，但压缩请求使用独立的无工具构造路径，
 * 避免普通工具定义和动态输入转换破坏摘要请求的可靠性。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val workspaceHostAccess: Boolean,
    val memories: List<MemoryFile>,
    val tools: List<Tool>,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        // 已裁剪的工具输出与已省略的附件必须在文档解析 / OCR 之前换成占位文本，否则仍会被解析和识别
        HistoryTrimTransformer,
        AttachmentOmitTransformer,
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        forCompression: Boolean = false,
        workspaceBindingIsCurrent: () -> Boolean = { true },
        currentMessages: () -> List<UIMessage> = { conversation.currentMessages },
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            workspaceHostAccess = conversation.workspaceHostAccess,
            memories = if (!forCompression && assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            tools = if (forCompression) emptyList() else chatToolFactory.createTools(
                currentMessages = { conversation.contextState.modelHistory(currentMessages()) },
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                workspaceHostAccess = conversation.workspaceHostAccess,
                workspaceBindingIsCurrent = workspaceBindingIsCurrent,
                providerSetting = provider,
            ),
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
        prepareContext: suspend (List<UIMessage>, suspend (ContextProjection) -> PreparedModelRequest) -> StepRequest,
        excludedToolNames: Set<String> = emptySet(),
    ): Pair<AgentRequest, AgentHooks> {
        val enabledTools = turn.tools.filterNot { it.name in excludedToolNames }
        val executorTools = if (shouldUseVisualTextPdf(turn.providerSetting, turn.model)) {
            enabledTools + buildVisualBookPageTool(context)
        } else {
            enabledTools
        }
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = executorTools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return prepareContext(messages) { projection ->
                    buildStep(turn, projection.render(), executorTools, processingStatus).measure(turn.providerSetting)
                }
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()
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
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).generateCompression(turn.providerSetting, prepared.step, turn.assistant.streamOutput)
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
     * 这里故意不复用普通聊天的 buildStep：普通请求会注册工具、做工作区提醒、文档解析、OCR 和模板转换，
     * 这些行为会让摘要请求变得不确定，甚至让模型发起工具调用。压缩只保留安全的历史裁剪、附件省略和最终体积检查。
     */
    private suspend fun buildCompressionStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): PreparedModelRequest {
        val assistant = turn.assistant
        val sourceMessages = messages.map { it.withoutUncommittedPreview() }
        val system = "Generate an internal context handoff using only the supplied history. " +
            "Do not call tools or answer the old requests. Follow the final handoff instructions."
        val requestMessages = buildList {
            add(UIMessage.system(system).copy(isSynthetic = true))
            addAll(sourceMessages)
            add(UIMessage.user(compressPrompt))
        }.expandNotices().transforms(
            transformers = listOf(
                HistoryTrimTransformer,
                AttachmentOmitTransformer,
            ),
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = MutableStateFlow(null),
            workspaceCwd = turn.workspaceCwd,
            workspaceHostAccess = turn.workspaceHostAccess,
        )

        return prepareCompressionStep(requestMessages, assistant, turn.model, turn.providerSetting, turn.conversationId)
    }

    /** 一步请求实际发出的消息和参数；普通聊天保留现有 transformer 链 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        stepTools: List<Tool>,
        processingStatus: MutableStateFlow<String?>,
    ): StepRequest {
        val assistant = turn.assistant
        val sourceMessages = messages
        val pinnedBookUrls = mutableSetOf<String>()
        val pinnedBookParts = mutableListOf<UIMessagePart>()
        var pinnedOriginCreatedAt = sourceMessages.firstOrNull()?.createdAt

        val visualSpec = resolveVisualBookSpec(turn.providerSetting, turn.model)
        if (visualSpec != null) {
            val seenUrls = mutableSetOf<String>()
            val candidates = mutableListOf<Pair<UIMessage, UIMessagePart.Document>>()
            for (msg in sourceMessages) {
                for (part in msg.parts) {
                    if (part is UIMessagePart.Document && part.isVisualBookCandidateFormat() && seenUrls.add(part.url)) {
                        val source = VisualTextPdfConverter.sourceFile(part.url)
                        if (source != null && source.isFile && source.length() > VisualTextPdfConverter.MAX_SOURCE_BYTES) {
                            throw IllegalStateException("长文本附件超过视觉书页转换上限（32 MB）：${part.fileName}")
                        }
                        if (!VisualTextPdfConverter.isDefinitelyIneligible(
                                context = context,
                                document = part,
                                profile = visualSpec.profile,
                                minSourceChars = visualSpec.minSourceChars,
                            )
                        ) {
                            candidates += msg to part
                        }
                    }
                }
            }

            if (candidates.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    try {
                        for ((originMsg, doc) in candidates) {
                            val source = VisualTextPdfConverter.sourceFile(doc.url) ?: continue
                            val converted = try {
                                VisualTextPdfConverter.convert(
                                    context = context,
                                    source = source,
                                    displayName = doc.fileName,
                                    mime = doc.mime,
                                    profile = visualSpec.profile,
                                    minSourceChars = visualSpec.minSourceChars,
                                    onProgress = { processingStatus.value = it },
                                )
                            } catch (error: kotlinx.coroutines.CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Log.e(TAG, "Failed to convert ${doc.fileName} to visual book", error)
                                throw IllegalStateException(
                                    "长文本转视觉书页失败：${doc.fileName}（${error.message ?: "未知错误"}）",
                                    error,
                                )
                            }
                            if (converted != null) {
                                if (pinnedBookUrls.isEmpty()) {
                                    pinnedOriginCreatedAt = originMsg.createdAt
                                }
                                pinnedBookUrls += doc.url
                                pinnedBookParts += buildVisualBookParts(doc.fileName, converted, visualSpec)
                            }
                        }
                    } finally {
                        processingStatus.value = null
                    }
                }
            }
        }

        val retainedMessages = sourceMessages
            .mapNotNull { message ->
                if (pinnedBookUrls.isEmpty()) {
                    message
                } else {
                    val parts = message.parts.filterNot {
                        it is UIMessagePart.Document && it.url in pinnedBookUrls
                    }
                    message.copy(parts = parts).takeIf { parts.isNotEmpty() }
                }
            }

        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(turn.memories))
                }
                // 工具prompt
                stepTools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(turn.model, sourceMessages))
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            if (pinnedBookParts.isNotEmpty()) {
                add(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = pinnedBookParts,
                        createdAt = pinnedOriginCreatedAt ?: Clock.System.now()
                            .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()),
                        isSynthetic = true,
                    )
                )
            }
            addAll(retainedMessages)
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
            workspaceHostAccess = turn.workspaceHostAccess,
        ).expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = stepTools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

/** 摘要的本地预留与服务端输出上限分开：部分 OpenAI 兼容网关拒绝聊天请求中本来没有的上限字段。 */
internal suspend fun prepareCompressionStep(
    messages: List<UIMessage>,
    assistant: Assistant,
    model: Model,
    provider: ProviderSetting,
    conversationId: Uuid,
): PreparedModelRequest {
    val reserve = model.contextLength.takeIf { it > 0 }
        ?.let { minOf(COMPRESSION_MAX_TOKENS, (it / 4).coerceAtLeast(1)) } ?: COMPRESSION_MAX_TOKENS
    val params = TextGenerationParams(
        model = model.copy(tools = emptySet()),
        temperature = assistant.temperature,
        topP = assistant.topP,
        maxTokens = if (provider is ProviderSetting.OpenAI) {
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
    return StepRequest(messages, params).measure(provider, outputReserve = reserve)
}

/** 兼容只支持流式的 OpenAI 网关；预览仍只交付完整结果，不向会话写入增量。 */
internal suspend fun <T : ProviderSetting> Provider<T>.generateCompression(
    providerSetting: T,
    step: StepRequest,
    streamOutput: Boolean,
): TextGenerationResult = if (providerSetting is ProviderSetting.OpenAI && streamOutput) {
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
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
        .takeIf(String::isNotBlank)
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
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
