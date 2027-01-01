package me.rerere.ai.provider

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.uuid.Uuid

/** 账号登录得到的 OAuth 凭据 */
@Serializable
data class OAuthCredential(
    val accessToken: String,
    val refreshToken: String? = null,
    // access token 过期时间（毫秒时间戳），0 表示未知
    val expiresAt: Long = 0L,
    // 厂商侧的账号/工作区 ID，ChatGPT 请求需要带上
    val accountId: String? = null,
    // 以下仅用于界面展示
    val email: String? = null,
    val plan: String? = null,
) {
    override fun toString(): String =
        "OAuthCredential(accessToken=${accessToken.masked()}, refreshToken=${refreshToken?.masked()}, " +
            "expiresAt=$expiresAt, accountId=$accountId, email=$email, plan=$plan)"

    private fun String.masked(): String = if (length <= 8) "***" else "${take(4)}***${takeLast(4)}"
}

@Serializable
enum class ClaudePromptCacheTtl(val apiValue: String?) {
    @SerialName("5m")
    FIVE_MINUTES(null),

    @SerialName("1h")
    ONE_HOUR("1h")
}

/**
 * Legacy stored values. New choices keep combination policy separate from wire encoding.
 */
@Serializable
enum class GoogleBuiltInToolCompatMode {
    /** 按 API 适配：Developer API/代理请求服务端调用明细，Vertex 不主动请求 */
    @SerialName("standard")
    STANDARD,

    /** 蛇形命名模式：改为携带 tool_config.include_server_side_tool_invocations = true */
    @SerialName("snake_case")
    SNAKE_CASE_TOOL_CONFIG,

    /** 优先函数工具：存在客户端工具时跳过内置工具，不自动改用外部搜索 */
    @SerialName("prefer_function_tools")
    PREFER_FUNCTION_TOOLS,
}

/**
 * 在对话中途切换不同 Google 渠道（尤其切到 Vertex AI）时，历史消息中思考签名的处理策略
 */
@Serializable
enum class GoogleCrossChannelThoughtPolicy {
    /** 跳过其他渠道生成的思考块，并为跨渠道/缺失签名的 functionCall 填充跳过校验哨兵 */
    @SerialName("skip_foreign_thought")
    SKIP_FOREIGN_THOUGHT_AND_BYPASS_TOOLS,

    /** 旧格式可读；仅在来源兼容时允许保留思考，跨域调用使用校验占位 */
    @SerialName("strip_signature_keep_text")
    STRIP_SIGNATURE_KEEP_THOUGHT_TEXT,

    /** 只透传已获准的原生签名，不为旧工具补校验占位 */
    @SerialName("passthrough")
    PASSTHROUGH,
}

/**
 * 长文本转视觉书页的传输格式（Google Gemini 协议）
 */
@Serializable
enum class GoogleVisualBookMode {
    @SerialName("off")
    OFF,

    /** 矢量双栏 PDF（体积最小，搭配 Gemini 4 PAGE_IMAGE 计费） */
    @SerialName("vector_pdf")
    VECTOR_PDF,

    /** 1-bit 纯黑白零文字层位图 PDF（兼容不支持矢量抽取或抽错字体的第三方反代） */
    @SerialName("bitmap_pdf")
    BITMAP_PDF,

    /** 1-bit 纯黑白多栏 PNG 图片（无损直通，兼容完全不支持 PDF 的反代） */
    @SerialName("image")
    IMAGE,
}

/**
 * 长文本转视觉书页的传输格式（OpenAI / Claude 协议）
 */
@Serializable
enum class VisualBookMode {
    @SerialName("off")
    OFF,

    /** 1-bit 纯黑白多栏 PNG 图片（无损直通，穿透所有 image_url / input_image 接口） */
    @SerialName("image")
    IMAGE,

    /** 1-bit 纯黑白零文字层位图 PDF（180 DPI 物理画框，单文件/分卷发送） */
    @SerialName("bitmap_pdf")
    BITMAP_PDF,
}

/**
 * 长文本转视觉书页的触发字符数阈值
 */
@Serializable
enum class VisualBookMinChars(val minChars: Int) {
    @SerialName("50k")
    CHARS_50K(50_000),

    @SerialName("200k")
    CHARS_200K(200_000),
}

/**
 * 长文本转视觉 PDF 的服务端渲染分辨率档位
 */
@Serializable
enum class GoogleVisualTextPdfResolution(
    val generateContentLevel: String,
    val interactionsLevel: String,
) {
    /** 标准双栏（约 540 Tokens/页，适合 25 万～220 万字长篇） */
    @SerialName("medium")
    MEDIUM("MEDIA_RESOLUTION_MEDIUM", "medium"),

    /** 省流超长（约 266 Tokens/页，适合 200 万～450 万字超长篇） */
    @SerialName("low")
    LOW("MEDIA_RESOLUTION_LOW", "low"),
}

@Serializable
sealed class ProviderSetting {
    abstract val id: Uuid
    abstract val enabled: Boolean
    abstract val name: String
    abstract val models: List<Model>
    abstract val customHeaders: List<CustomHeader>

    abstract val builtIn: Boolean

    fun addModel(model: Model): ProviderSetting = copyProvider(models = models + model)

    fun editModel(model: Model): ProviderSetting =
        copyProvider(models = models.map { if (it.id == model.id) model.copy() else it })

    fun delModel(model: Model): ProviderSetting = copyProvider(models = models.filter { it.id != model.id })

    fun moveMove(from: Int, to: Int): ProviderSetting =
        copyProvider(models = models.toMutableList().apply { add(to, removeAt(from)) })

    abstract fun copyProvider(
        id: Uuid = this.id,
        enabled: Boolean = this.enabled,
        name: String = this.name,
        models: List<Model> = this.models,
        customHeaders: List<CustomHeader> = this.customHeaders,
        builtIn: Boolean = this.builtIn,
    ): ProviderSetting

    @Serializable
    @SerialName("openai")
    data class OpenAI(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "OpenAI",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery = QuotaQuery(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        override var apiKey: String = "",
        override var baseUrl: String = "https://api.openai.com/v1",
        var chatCompletionsPath: String = "/chat/completions",
        var useResponseApi: Boolean = false,
        var includeHistoryReasoning: Boolean = true,
        var responsesPath: String = "/responses",
        var clientCompat: ClientCompatProfile? = null,
        // 旧版布尔字段仅保留用于历史配置反序列化迁移，新逻辑统一读 effectiveClientCompat
        val restrictedResponses: Boolean = false,
        var visualBookMode: VisualBookMode = VisualBookMode.OFF,
        var visualBookMinChars: VisualBookMinChars = VisualBookMinChars.CHARS_200K,
    ) : ApiKey() {
        val effectiveClientCompat: ClientCompatProfile
            get() = when (clientCompat) {
                ClientCompatProfile.CODEX, ClientCompatProfile.DSH, ClientCompatProfile.NONE -> clientCompat!!
                ClientCompatProfile.CLAUDE_CODE, ClientCompatProfile.ANTIGRAVITY -> ClientCompatProfile.NONE
                null -> if (restrictedResponses) ClientCompatProfile.CODEX else ClientCompatProfile.NONE
            }

        val codexCompatActive: Boolean
            get() = effectiveClientCompat == ClientCompatProfile.CODEX
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
            )
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("google")
    data class Google(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Google",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery =
            QuotaQuery(headers = listOf(CustomHeader("x-goog-api-key", "{{apiKey}}"))),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        override var apiKey: String = "",
        override var baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
        var vertexAI: Boolean = false,
        var useServiceAccount: Boolean = false,
        var privateKey: String = "", // only for vertex AI service account
        var serviceAccountEmail: String = "", // only for vertex AI service account
        var location: String = "us-central1", // only for vertex AI service account
        var projectId: String = "", // only for vertex AI service account
        var useInteractionsApi: Boolean = false, // vertex AI: service account + global/us/eu location only
        var clientCompat: ClientCompatProfile? = null,
        // Only a missing clientCompat falls back to the legacy flag.
        val gatewayCompatibility: Boolean = false,
        // 附件（PDF/视频/音频）通过 Gemini Files API 上传，以 fileData 引用发送
        var useNativeFileUpload: Boolean = true,
        // 附件以 Base64 inlineData 直接塞进请求（无法访问上传接口的第三方反代用这个）
        var useInlineFileUpload: Boolean = false,
        // 长 TXT/EPUB 在 Gemini 4（Files API 或 Inline Base64）下转为双栏页面图像 PDF（旧布尔字段保留做反序列化兼容）
        var compressLongTextAsVisualPdf: Boolean = false,
        var visualBookMode: GoogleVisualBookMode? = null,
        var visualTextPdfResolution: GoogleVisualTextPdfResolution = GoogleVisualTextPdfResolution.MEDIUM,
        var visualBookMinChars: VisualBookMinChars = VisualBookMinChars.CHARS_200K,
        // Compatibility read only; don't migrate saved choices when switching profiles.
        val builtInToolCompatMode: GoogleBuiltInToolCompatMode = GoogleBuiltInToolCompatMode.STANDARD,
        // 对话中切换不同 Google 渠道（尤其切到 Vertex AI）时对历史思考签名的处理策略
        var crossChannelThoughtPolicy: GoogleCrossChannelThoughtPolicy =
            GoogleCrossChannelThoughtPolicy.SKIP_FOREIGN_THOUGHT_AND_BYPASS_TOOLS,
        // JsonInstant encodes defaults. Omit absent overrides even in stored request snapshots.
        @EncodeDefault(EncodeDefault.Mode.NEVER) val normalTools: GoogleToolOptions? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val antigravityTools: GoogleToolOptions? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val dshTools: GoogleToolOptions? = null,
    ) : ApiKey() {
        val effectiveClientCompat: ClientCompatProfile
            get() = if (vertexAI) ClientCompatProfile.NONE else when (val profile = clientCompat) {
                ClientCompatProfile.ANTIGRAVITY, ClientCompatProfile.DSH, ClientCompatProfile.NONE -> profile
                ClientCompatProfile.CODEX, ClientCompatProfile.CLAUDE_CODE -> ClientCompatProfile.NONE
                null -> if (gatewayCompatibility) ClientCompatProfile.ANTIGRAVITY else ClientCompatProfile.NONE
            }

        val compatibility: GoogleCompatibility get() = GoogleCompatibility(this)

        val effectiveVisualBookMode: GoogleVisualBookMode
            get() = visualBookMode ?: if (compressLongTextAsVisualPdf) {
                GoogleVisualBookMode.VECTOR_PDF
            } else {
                GoogleVisualBookMode.OFF
            }
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
            )
        }
    }

    @Serializable
    @SerialName("claude")
    data class Claude(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Claude",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery = QuotaQuery(headers = listOf(CustomHeader("x-api-key", "{{apiKey}}"))),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        override var apiKey: String = "",
        override var baseUrl: String = "https://api.anthropic.com/v1",
        var clientCompat: ClientCompatProfile? = null,
        // 旧版布尔字段仅保留用于历史配置反序列化迁移，新逻辑统一读 effectiveClientCompat / messagesCompatActive
        val messagesCompatibility: Boolean = false,
        var promptCaching: Boolean = false,
        var promptCacheTtl: ClaudePromptCacheTtl = ClaudePromptCacheTtl.FIVE_MINUTES,
        var visualBookMode: VisualBookMode = VisualBookMode.OFF,
        var visualBookMinChars: VisualBookMinChars = VisualBookMinChars.CHARS_200K,
    ) : ApiKey() {
        val effectiveClientCompat: ClientCompatProfile
            get() = when (clientCompat) {
                ClientCompatProfile.CLAUDE_CODE, ClientCompatProfile.DSH, ClientCompatProfile.NONE -> clientCompat!!
                ClientCompatProfile.CODEX, ClientCompatProfile.ANTIGRAVITY -> ClientCompatProfile.NONE
                null -> if (messagesCompatibility) ClientCompatProfile.CLAUDE_CODE else ClientCompatProfile.NONE
            }

        val messagesCompatActive: Boolean
            get() = effectiveClientCompat != ClientCompatProfile.NONE || messagesCompatibility
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
            )
        }
    }

    /** 用 API Key 鉴权、地址可以自填的提供商 */
    @Serializable
    sealed class ApiKey : ProviderSetting() {
        abstract val apiKey: String
        abstract val baseUrl: String

        /** 用户自定义的额度查询 */
        abstract val quotaQuery: QuotaQuery

        abstract fun withQuotaQuery(query: QuotaQuery): ApiKey
    }

    /**
     * 绑定官方账号的提供商。
     *
     * 没有 baseUrl 和 apiKey：请求地址由具体类型写死，凭据只能通过账号登录获得，保证 token
     * 不会被发到第三方地址。凭据由 app 层的账号管理负责登录、刷新和写回，界面编辑不应改动它。
     */
    @Serializable
    sealed class Account : ProviderSetting() {
        /** 未登录时为 null */
        abstract val credential: OAuthCredential?

        abstract fun withCredential(credential: OAuthCredential?): Account
    }

    @Serializable
    @SerialName("chatgpt")
    data class ChatGPT(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "ChatGPT",
        override val models: List<Model> = emptyList(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        override val credential: OAuthCredential? = null,
    ) : Account() {
        override fun withCredential(credential: OAuthCredential?): Account = copy(credential = credential)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
            )
        }
    }

    @Serializable
    @SerialName("grok")
    data class Grok(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "Grok",
        override val models: List<Model> = emptyList(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        override val credential: OAuthCredential? = null,
    ) : Account() {
        override fun withCredential(credential: OAuthCredential?): Account = copy(credential = credential)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
            )
        }
    }

    companion object {
        val Types by lazy {
            listOf(
                OpenAI::class,
                Google::class,
                Claude::class,
            )
        }
    }
}

/** Runtime connection settings for a model must not recursively carry the provider's model list. */
fun ProviderSetting.withoutModels(): ProviderSetting = copyProvider(models = emptyList())

val ProviderSetting.activeClientCompat: ClientCompatProfile
    get() = when (this) {
        is ProviderSetting.OpenAI -> effectiveClientCompat
        is ProviderSetting.Google -> effectiveClientCompat
        is ProviderSetting.Claude -> effectiveClientCompat
        is ProviderSetting.Account -> ClientCompatProfile.NONE
    }
