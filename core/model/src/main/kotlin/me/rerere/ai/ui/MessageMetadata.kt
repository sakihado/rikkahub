package me.rerere.ai.ui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.util.json

/**
 * [UIMessagePart.metadata] 的类型安全 schema
 *
 * metadata 在序列化层仍然是 [JsonObject], 这里只是为读写提供编译期类型:
 * - 读: `part.metadataAs<ClaudeReasoningMetadata>()?.signature`
 * - 写: `part.copy(metadata = ClaudeReasoningMetadata(signature = ...).toMetadata())`
 *
 * 所有字段必须可空且 key 与历史数据保持一致(必要时用 [SerialName]),
 * 否则旧会话中持久化的 metadata 将无法解析
 */
sealed interface PartMetadata

/**
 * Claude thinking block 的元数据, 回传时需要携带 signature
 *
 * [redactedData] 不为空时这一块是 redacted_thinking, 没有可见文本, 回传时原样带上加密数据
 */
@Serializable
data class ClaudeReasoningMetadata(
    val signature: String? = null,
    @SerialName("claude_redacted_data")
    val redactedData: String? = null,
) : PartMetadata

/**
 * OpenAI Responses API reasoning item 的元数据, 回传时需要携带 id 和 encrypted_content
 */
@Serializable
data class OpenAIReasoningMetadata(
    @SerialName("reasoning_id")
    val reasoningId: String? = null,
    @SerialName("encrypted_content")
    val encryptedContent: String? = null,
) : PartMetadata

/**
 * 服务端工具原始块所属的 wire protocol，与实际提供商品牌无关。
 */
@Serializable
enum class ServerToolProtocol {
    @SerialName("openai_responses")
    OPENAI_RESPONSES,

    @SerialName("anthropic_messages")
    ANTHROPIC_MESSAGES,

    @SerialName("google_generate_content")
    GOOGLE_GENERATE_CONTENT,

    @SerialName("google_interactions")
    GOOGLE_INTERACTIONS,
}

/**
 * Provider 服务端工具的原始协议块。
 *
 * 通用字段保存在 [UIMessagePart.ServerTool] 自身；这里额外保留 Provider 原始调用/结果，供多轮请求
 * 原样回传。OpenAI Responses API 通常只使用 [call]，Claude 则分别使用 [call] 和 [result]。
 */
@Serializable
data class ServerToolMetadata(
    @SerialName("server_tool_protocol")
    val protocol: ServerToolProtocol? = null,
    @SerialName("server_tool_call")
    val call: JsonObject? = null,
    @SerialName("server_tool_call_index")
    val callIndex: Int? = null,
    @SerialName("server_tool_result")
    val result: JsonObject? = null,
    @SerialName("server_tool_result_index")
    val resultIndex: Int? = null,
    @SerialName("signature_origin")
    val signatureOrigin: String? = null,
) : PartMetadata

/**
 * OpenRouter Chat Completions 的结构化 reasoning_details，工具调用续轮时需要原样回传。
 */
@Serializable
data class OpenRouterReasoningMetadata(
    @SerialName("openrouter_reasoning_details")
    val reasoningDetails: JsonArray? = null,
) : PartMetadata

/**
 * Google Gemini 部件的 thoughtSignature，回传时需要携带
 *
 * [signatureOrigin] 记录签发该签名的渠道指纹（如 vertex 项目或 AI Studio/代理标识），
 * 用于在对话中切换渠道（尤其是切到 Vertex AI）时识别不兼容的外域签名。
 * [isThought] 仅在纯签名占位 part 上用于标记原始 part 是否带有 `"thought": true`。
 */
@Serializable
data class GoogleThoughtMetadata(
    val thoughtSignature: String? = null,
    @SerialName("signature_origin")
    val signatureOrigin: String? = null,
    @SerialName("is_thought")
    val isThought: Boolean? = null,
    // 原始 part 没有 text 等载荷字段。null 表示旧记录，保留旧版的空 text 回放行为。
    @SerialName("google_signature_only")
    val signatureOnly: Boolean? = null,
) : PartMetadata

/**
 * Google Interactions API 的 thought / function_call step 签名，无状态多轮时需要原样回传。
 *
 * 与 [GoogleThoughtMetadata] 使用不同的 key，避免在 generateContent 与 Interactions 之间切换时
 * 把一种协议的签名发给另一种协议。
 */
@Serializable
data class GoogleInteractionsMetadata(
    @SerialName("interactions_signature")
    val signature: String? = null,
) : PartMetadata

/**
 * Google Gemini Files API 已上传文件的引用元数据，缓存在内存或消息部件上以转换为 fileData / uri
 */
@Serializable
data class GoogleFileDataMetadata(
    val fileUri: String? = null,
    val mimeType: String? = null,
    // 该部件改为以 Base64 inlineData 发送，而不是 fileData 引用
    @SerialName("inline_data")
    val inlineData: Boolean? = null,
) : PartMetadata

/** Request-only processing hints for text files converted to visual PDFs. */
@Serializable
data class GoogleVisualTextPdfMetadata(
    @SerialName("page_image_only")
    val pageImageOnly: Boolean? = null,
    @SerialName("media_resolution")
    val mediaResolution: String? = null,
    @SerialName("visual_book_pdf")
    val visualBookPdf: Boolean? = null,
) : PartMetadata

/**
 * Request-only hints for 1-bit monochrome PNG book pages generated from long TXT/EPUB files.
 *
 * Marks the image so [me.rerere.ai.util.encodeBase64] streams raw lossless PNG bytes instead of
 * re-compressing to JPEG, and carries protocol-specific resolution hints (`detail` / `mediaResolution`).
 */
@Serializable
data class VisualBookImageMetadata(
    @SerialName("visual_book_page")
    val visualBookPage: Boolean? = null,
    @SerialName("openai_detail")
    val openAiDetail: String? = null,
    @SerialName("google_media_resolution")
    val googleMediaResolution: String? = null,
) : PartMetadata

fun UIMessagePart.isVisualBookPdfPart(): Boolean =
    this is UIMessagePart.Document &&
        metadataAs<GoogleVisualTextPdfMetadata>()?.let {
            it.pageImageOnly == true || it.visualBookPdf == true
        } == true

fun UIMessagePart.isVisualBookImagePart(): Boolean =
    this is UIMessagePart.Image &&
        metadataAs<VisualBookImageMetadata>()?.visualBookPage == true

fun UIMessagePart.isVisualBookPart(): Boolean =
    isVisualBookPdfPart() || isVisualBookImagePart()

/**
 * 附件体积压缩：该部件已被「压缩附件」标记为省略，请求时替换成一行占位文本。
 *
 * 原文件仍然保留在本地，用户可以在界面上点单张恢复。
 */
@Serializable
data class AttachmentBudgetMetadata(
    val omitted: Boolean? = null,
    // 省略时估算的请求体积（字节），仅用于界面展示与「压缩附件」的体积预览
    @SerialName("omitted_bytes")
    val omittedBytes: Long? = null,
) : PartMetadata

/**
 * 历史工具输出裁剪：该工具或服务端搜索部件已被「裁剪历史」标记，请求时替换成简短占位文本。
 *
 * 原始输出仍然保留在本地会话中，界面渲染、搜索引用与详情预览不受影响，可随时单项恢复。
 */
@Serializable
data class HistoryTrimMetadata(
    val trimmed: Boolean? = null,
    @SerialName("trimmed_bytes")
    val trimmedBytes: Long? = null,
) : PartMetadata

/**
 * 大型工具输出的持久化归档信息。
 *
 * 工具执行时可能只把预览写入消息，把完整文本放在应用私有目录。该元数据让历史读取工具
 * 能在不重新执行工具的情况下读取完整的上一次输出。
 */
@Serializable
data class ToolOutputArchiveMetadata(
    @SerialName("tool_output_archive_id")
    val archiveId: String? = null,
    @SerialName("tool_output_total_chars")
    val totalChars: Int? = null,
    @SerialName("tool_output_total_bytes")
    val totalBytes: Long? = null,
) : PartMetadata

/**
 * 文件编辑类工具(如 workspace_edit_file)输出部件的元数据,
 * 携带 unified diff 文本供 UI 渲染 diff view, 不会发送给 API
 */
@Serializable
data class DiffMetadata(
    val diff: String? = null,
) : PartMetadata

/**
 * 将 metadata 解析为类型化的 [PartMetadata], 解析失败或 metadata 为 null 时返回 null
 *
 * 由于 json 配置了 ignoreUnknownKeys, 不同 provider 的 metadata 互不干扰
 * (例如切换 provider 后, OpenAI 写入的 reasoning 元数据不会影响 Claude 的解析)
 */
inline fun <reified T : PartMetadata> UIMessagePart.metadataAs(): T? = metadata?.let {
    runCatching { json.decodeFromJsonElement<T>(it) }.getOrNull()
}

/**
 * 将类型化的 [PartMetadata] 编码为 metadata [JsonObject]
 *
 * 由于 json 配置了 explicitNulls = false, 值为 null 的字段不会写入
 */
inline fun <reified T : PartMetadata> T.toMetadata(): JsonObject =
    json.encodeToJsonElement(this).jsonObject
