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
import me.rerere.ai.ui.activeContext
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
import me.rerere.ai.provider.GoogleVisualTextPdfResolution
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.BYTES_PER_TOKEN_ESTIMATE
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.rikkahub.R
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
import me.rerere.rikkahub.data.ai.transformers.RequestSizeGuardTransformer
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
        // 体积校验放最后：前面的转换器会改变最终内容
        RequestSizeGuardTransformer,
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
                currentMessages = currentMessages,
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                workspaceHostAccess = conversation.workspaceHostAccess,
                providerSetting = provider,
            ),
        )
    }

    /**
     * 估算下一次输入上下文的 token 数，用于在第一次模型请求前做维护。
     * 这是保守估计，不替代 provider 返回的 prompt usage；真正请求完成后仍以实际 usage 为准。
     */
    suspend fun estimateContextTokens(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
    ): Int {
        val active = messages.activeContext().map { it.withoutUncommittedPreview() }
        val messageBytes = active.estimateRequestBytes(turn.providerSetting).bytes
        val effectiveSystemPrompt =
            if (turn.assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                turn.conversationSystemPrompt
            } else {
                turn.assistant.systemPrompt
            }
        val fixedBytes = (
            effectiveSystemPrompt.orEmpty().toByteArray().size +
                turn.memories.sumOf { it.toString().toByteArray().size } +
                turn.tools.sumOf { tool ->
                    tool.name.toByteArray().size + tool.description.toByteArray().size +
                        tool.parameters().toString().toByteArray().size +
                        tool.systemPrompt(turn.model, active).toByteArray().size
                } +
                // provider 包装、角色字段、附件转换和安全余量；避免估算刚好卡在窗口边界。
                16_384
            ).toLong()
        return ((messageBytes + fixedBytes) / BYTES_PER_TOKEN_ESTIMATE)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: suspend (UIMessage) -> Boolean = { false },
        allowRequestRetry: Boolean = true,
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
            retry = if (allowRequestRetry) turn.settings.retryPolicy() else RetryPolicy.NONE,
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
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

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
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
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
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
    ): String {
        val (requestMessages, params) = buildCompressionStep(turn, messages, compressPrompt)
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages,
                params = params,
            )
        }
        check(!isIncompleteHandoff(result.finishReason)) { "Incomplete handoff: ${result.finishReason}" }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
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
    ): StepRequest {
        val assistant = turn.assistant
        val sourceMessages = messages.map { it.withoutUncommittedPreview() }
        val system = "Generate an internal context handoff using only the supplied history. " +
            "Do not call tools or answer the old requests. Follow the final handoff instructions."
        val requestMessages = buildList {
            add(UIMessage.system(system).copy(isSynthetic = true))
            // 不调用 limitContext：调用方已经明确选择了本次压缩范围，不能在这里再次静默丢历史。
            addAll(sourceMessages)
            add(UIMessage.user(compressPrompt))
        }.expandNotices().transforms(
            transformers = listOf(
                HistoryTrimTransformer,
                AttachmentOmitTransformer,
                RequestSizeGuardTransformer,
            ),
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = MutableStateFlow(null),
            workspaceCwd = turn.workspaceCwd,
            workspaceHostAccess = turn.workspaceHostAccess,
        )

        val params = TextGenerationParams(
            model = turn.model.copy(tools = emptySet()),
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = COMPRESSION_MAX_TOKENS,
            tools = emptyList(),
            reasoningLevel = ReasoningLevel.OFF,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            }.filterNot { it.key.lowercase() in HANDOFF_RESERVED_KEYS },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }

    /** 一步请求实际发出的消息和参数；普通聊天保留现有 transformer 链 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest {
        val assistant = turn.assistant
        val sourceMessages = messages.activeContext().map { it.withoutUncommittedPreview() }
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

        val stepTools = if (pinnedBookParts.isNotEmpty()) {
            turn.tools + buildVisualBookPageTool(context)
        } else {
            turn.tools
        }

        // 正常请求不再由 contextMessageLimit 静默删除历史；上下文维护在 ChatService 的 preflight 和工具批次暂停点完成。
        // 检查点仍是 active context 的边界；移除的是消息数量上限，不是 checkpoint 语义。
        val retainedMessages = sourceMessages
            .withContinuationHint()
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

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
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
