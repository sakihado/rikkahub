package me.rerere.ai.provider

import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessagePart

enum class ProviderProtocol(val wireId: String, val builtIns: Set<BuiltInTools> = emptySet()) {
    OPENAI_CHAT_COMPLETIONS("openai_chat_completions"),
    OPENAI_RESPONSES("openai_responses", setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration)),
    GOOGLE_GENERATE_CONTENT("google_generate_content", setOf(BuiltInTools.Search, BuiltInTools.UrlContext)),
    GOOGLE_INTERACTIONS("google_interactions", setOf(BuiltInTools.Search, BuiltInTools.UrlContext)),
    CLAUDE_MESSAGES("claude_messages", setOf(BuiltInTools.Search)),
}

/** Transport completion (including a gateway's bare DONE) is checked separately.
 * Preserve compatible Chat stops, but do not give an unknown explicit stop local execution rights. */
enum class ToolTermination { COMPLETE, TRUNCATED, REJECTED }

fun ProviderProtocol.toolTermination(reason: String?): ToolTermination {
    val end = reason?.lowercase() ?: return ToolTermination.COMPLETE
    if (end == "incomplete:content_filter") return ToolTermination.REJECTED
    if (end.startsWith("incomplete")) return ToolTermination.TRUNCATED
    val complete = when (end) {
        "length", "max_tokens", "max_output_tokens", "model_context_window_exceeded",
        "continuation", "requires_continuation", "pause_turn" -> return ToolTermination.TRUNCATED
        "stop", "tool_calls", "function_call" -> true
        "tool_use", "end_turn" -> this == ProviderProtocol.CLAUDE_MESSAGES
        "completed" -> this == ProviderProtocol.OPENAI_RESPONSES || this == ProviderProtocol.GOOGLE_INTERACTIONS
        "requires_action" -> this == ProviderProtocol.GOOGLE_INTERACTIONS
        else -> false
    }
    return if (complete) ToolTermination.COMPLETE else ToolTermination.REJECTED
}

/** Request policy only. Rendering, upload and wire formats stay with their existing owners. */
class ProviderCapabilities private constructor(provider: ProviderSetting?, model: Model) {
    enum class Pdf {
        TEXT, NATIVE, INLINE;

        fun accepts(document: UIMessagePart.Document) = this != TEXT &&
            (document.mime.equals("application/pdf", true) || document.fileName.endsWith(".pdf", true))
    }

    enum class BookLayout { GOOGLE_VECTOR, GOOGLE_BITMAP, IMAGE, CHAT_IMAGE, RESPONSES_IMAGE, OPENAI_BITMAP, CLAUDE_BITMAP }
    data class Book(
        val layout: BookLayout,
        val minChars: Int,
        val resolution: GoogleVisualTextPdfResolution? = null,
        val detail: String? = null,
    )

    val protocol = provider?.requestProtocol()
    val declaredEfforts = model.reasoningCatalog?.takeIf {
        provider is ProviderSetting.Account && it.providerId == provider.id && it.modelId == model.modelId
    }?.efforts
    val pdf = pdfMode(provider)
    val acceptsImages = Modality.IMAGE in model.inputModalities
    val openAiHandoff = provider is ProviderSetting.OpenAI
    val thoughtPolicy = (provider as? ProviderSetting.Google)?.crossChannelThoughtPolicy
        ?: GoogleCrossChannelThoughtPolicy.PASSTHROUGH
    val toolCompat = (provider as? ProviderSetting.Google)?.effectiveToolCompat ?: GoogleBuiltInToolCompatMode.STANDARD
    private val interactions = protocol == ProviderProtocol.GOOGLE_INTERACTIONS
    val supportsBuiltInSearch = BuiltInTools.Search in protocol?.builtIns.orEmpty()
    val supportsFunctions = model.supportsFunctions

    fun allowsBuiltInTools(functionTools: Boolean) =
        interactions || !functionTools || toolCompat != GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS

    fun allowedBuiltIns(tools: Set<BuiltInTools>, functionTools: Boolean): Set<BuiltInTools> = when {
        tools.isEmpty() || !allowsBuiltInTools(functionTools) -> emptySet()
        protocol == null -> tools
        else -> tools.intersect(protocol.builtIns)
    }

    val book: Book? = when (provider) {
        is ProviderSetting.Google -> if (provider.vertexAI) null else {
            val gemini4 = ModelRegistry.GEMINI_4.match(model.modelId)
            val resolution = provider.visualTextPdfResolution.takeIf { gemini4 }
            val min = provider.visualBookMinChars.minChars
            when (provider.effectiveVisualBookMode) {
                GoogleVisualBookMode.OFF -> null
                GoogleVisualBookMode.VECTOR_PDF -> if (pdf == Pdf.TEXT || !gemini4) null
                    else Book(BookLayout.GOOGLE_VECTOR, min, resolution)
                GoogleVisualBookMode.BITMAP_PDF -> if (pdf == Pdf.TEXT) null
                    else Book(BookLayout.GOOGLE_BITMAP, min, resolution)
                GoogleVisualBookMode.IMAGE -> Book(BookLayout.IMAGE, min, resolution)
            }
        }
        is ProviderSetting.OpenAI -> {
            val min = provider.visualBookMinChars.minChars
            when (provider.visualBookMode) {
                VisualBookMode.OFF -> null
                VisualBookMode.IMAGE -> if (protocol == ProviderProtocol.OPENAI_RESPONSES) Book(BookLayout.RESPONSES_IMAGE, min, detail = "original")
                    else Book(BookLayout.CHAT_IMAGE, min, detail = "high")
                VisualBookMode.BITMAP_PDF -> Book(BookLayout.OPENAI_BITMAP, min)
            }
        }
        is ProviderSetting.Claude -> when (provider.visualBookMode) {
            VisualBookMode.OFF -> null
            VisualBookMode.IMAGE -> Book(BookLayout.IMAGE, provider.visualBookMinChars.minChars)
            VisualBookMode.BITMAP_PDF -> Book(BookLayout.CLAUDE_BITMAP, provider.visualBookMinChars.minChars)
        }
        else -> null
    }

    companion object {
        internal fun pdfMode(provider: ProviderSetting?) = when {
            provider !is ProviderSetting.Google || provider.vertexAI -> Pdf.TEXT
            provider.useNativeFileUpload -> Pdf.NATIVE
            provider.useInlineFileUpload -> Pdf.INLINE
            else -> Pdf.TEXT
        }

        fun resolve(provider: ProviderSetting?, model: Model) = ProviderCapabilities(provider, model)
    }
}

// Resolve protocol once from the effective connection settings. A new account type need not use Responses.
fun ProviderSetting.requestProtocol(): ProviderProtocol = when (this) {
    is ProviderSetting.OpenAI -> if (codexCompatActive || useResponseApi) ProviderProtocol.OPENAI_RESPONSES
        else ProviderProtocol.OPENAI_CHAT_COMPLETIONS
    is ProviderSetting.ChatGPT, is ProviderSetting.Grok -> ProviderProtocol.OPENAI_RESPONSES
    is ProviderSetting.Google -> if (useInteractionsApi && !gatewayActive &&
        (!vertexAI || (useServiceAccount && location in VERTEX_INTERACTIONS_LOCATIONS))) ProviderProtocol.GOOGLE_INTERACTIONS
        else ProviderProtocol.GOOGLE_GENERATE_CONTENT
    is ProviderSetting.Claude -> ProviderProtocol.CLAUDE_MESSAGES
}

fun ProviderSetting.usesResponsesApi(): Boolean = requestProtocol() == ProviderProtocol.OPENAI_RESPONSES

// Vertex AI 只有服务账号走 Interactions，且区域须为 global/us/eu，否则仍走 generateContent
private val VERTEX_INTERACTIONS_LOCATIONS = setOf("global", "us", "eu")

fun ProviderSetting.Google.usesInteractionsApi() = requestProtocol() == ProviderProtocol.GOOGLE_INTERACTIONS

val ProviderSetting.OpenAI.requestPath: String
    get() = if (usesResponsesApi()) responsesPath else chatCompletionsPath

val ProviderSetting.Google.gatewayActive: Boolean
    get() = !vertexAI && (effectiveClientCompat != ClientCompatProfile.NONE || gatewayCompatibility)

// Gemini generateContent: gateways without server-side invocation replay cannot mix native
// and function declarations. Interactions and Vertex retain their own protocol rules.
val ProviderSetting.Google.effectiveToolCompat: GoogleBuiltInToolCompatMode
    get() = if (gatewayActive) GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS else builtInToolCompatMode
