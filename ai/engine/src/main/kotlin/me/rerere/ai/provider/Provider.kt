package me.rerere.ai.provider

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ContinuationUsage
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage

/** Dispatch-scoped authority for providers that may start another generation within one
 * call. Not part of the measured/serializable parameters or a shared provider instance. */
class GenerationBinding(
    val check: suspend () -> Unit,
    val usageRecordId: Long?,
    val attemptId: kotlin.uuid.Uuid? = null,
    // Opt in only for a synchronous guard which can also run on an HTTP authenticator thread.
    // A normal generation's suspending attempt check must not run there.
    val beforeSend: (() -> Unit)? = null,
) : AbstractCoroutineContextElement(Key) {
    constructor(check: suspend () -> Unit) : this(check, null)
    companion object Key : CoroutineContext.Key<GenerationBinding>
}

// 提供商实现
// 采用无状态设计，使用时除了需要传入需要的参数外，还需要传入provider setting作为参数
interface Provider<T : ProviderSetting> {
    suspend fun listModels(providerSetting: T): List<Model>

    /** 查询额度，见 [ProviderQuota]。不支持或没有开启时返回 null */
    suspend fun getQuota(providerSetting: T): ProviderQuota? = null

    suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>

    suspend fun generateEmbedding(
        providerSetting: T,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult {
        error("Embedding generation is not supported")
    }

    suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported")
    }

    suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> {
        error("Image edit is not supported")
    }
}

@Serializable
data class TextGenerationResult(
    val id: String,
    val model: String,
    val message: UIMessage,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
    val continuation: ContinuationUsage? = null,
)

/** Collect a single streamed response without accepting a truncated transport as a complete message. */
suspend fun Flow<StreamChunk>.collectTextGeneration(model: Model): TextGenerationResult {
    val handler = StreamChunkHandler(model)
    var result = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), legacyModelId = model.id))
    var finish: StreamChunk.Finish? = null
    collect { chunk ->
        if (chunk is StreamChunk.Finish) finish = chunk
        result = handler.handle(result, chunk)
    }
    val terminal = finish?.takeIf { it.protocolCompleted } ?: throw java.io.EOFException("Incomplete model response")
    val message = result.last()
    return TextGenerationResult(
        id = terminal.responseId.orEmpty(),
        model = terminal.model ?: model.modelId,
        message = message,
        finishReason = terminal.finishReason,
        usage = message.usage,
        continuation = terminal.continuation,
    )
}

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val sessionId: String? = Uuid.random().toString(),
    // A legacy model flag is a default, never permission to search on an arbitrary request.
    val builtInTools: Set<BuiltInTools> = model.tools - BuiltInTools.Search,
) {
    val functionTools get() = if (model.supportsFunctions) tools else emptyList()
}

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class ImageEditParams(
    val model: Model,
    val prompt: String,
    val images: List<String>,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationParams(
    val model: Model,
    val input: List<String>,
    val dimensions: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationResult(
    val model: String,
    val embeddings: List<List<Float>>,
)

@Serializable
data class CustomHeader(
    val name: String,
    val value: String
)

/** Shared by dispatch, file ownership and continuation identity. Keep preset order stable. */
fun ProviderSetting.effectiveHeaders(headers: List<CustomHeader>): List<CustomHeader> {
    fun List<CustomHeader>.exceptNamesIn(other: List<CustomHeader>) = filter { base ->
        other.none { it.name.equals(base.name, ignoreCase = true) }
    }
    val preset = ClientCompatRegistry.staticHeadersFor(activeClientCompat)
    val custom = customHeaders.exceptNamesIn(headers) + headers
    // Google simulation fixes its identity. DSH on other providers remains a default.
    return if (this is ProviderSetting.Google) preset + custom.exceptNamesIn(preset)
        else preset.exceptNamesIn(custom) + custom
}

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement
)
