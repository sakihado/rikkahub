package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    // 上下文窗口大小(token)
    val contextLength: Int = DEFAULT_CONTEXT_LENGTH,
    // 单次请求体上限（MB），0 表示不限制
    val requestSizeLimitMb: Int = 0,
    // Keep channel constraints separate: editing the local window must never widen either limit.
    val providerContextLength: Int? = null,
    val providerInputLimit: Int? = null,
    val contextLengthExplicit: Boolean = false,
    // Older entries stored this preference among the protocol tools.
    val searchDefault: SearchDefault = if (BuiltInTools.Search in tools) SearchDefault.BUILT_IN else SearchDefault.PRESET,
    // Account directory hints, not execution settings. Null = no statement, empty = no levels.
    // JsonInstant encodes defaults. Leave old snapshots and serialized request keys byte-compatible.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val reasoningCatalog: ReasoningCatalog? = null,
) {
    val supportsFunctions get() = ModelAbility.TOOL in abilities

    companion object {
        const val DEFAULT_CONTEXT_LENGTH = 1_000_000
    }
}

/**
 * 按空格分隔的关键词筛选模型：忽略大小写，每个关键词都要命中模型 ID 或显示名称的一部分，
 * 关键词之间不要求顺序。没有关键词时返回原列表。
 */
fun List<Model>.filterByKeywords(query: String): List<Model> {
    val keywords = query.split(" ").filter { it.isNotBlank() }
    if (keywords.isEmpty()) return this
    return filter { model ->
        keywords.all { keyword ->
            model.modelId.contains(keyword, ignoreCase = true) ||
                model.displayName.contains(keyword, ignoreCase = true)
        }
    }
}

@Serializable
data class ReasoningCatalog(val modelId: String, val providerId: Uuid?, val efforts: List<String>)

@Serializable
enum class SearchDefault { PRESET, OFF, EXTERNAL, BUILT_IN }

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()
}
