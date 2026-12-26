package me.rerere.ai.provider

import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessagePart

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

    val pdf = pdfMode(provider)
    val acceptsImages = Modality.IMAGE in model.inputModalities
    val openAiHandoff = provider is ProviderSetting.OpenAI
    val thoughtPolicy = (provider as? ProviderSetting.Google)?.crossChannelThoughtPolicy
        ?: GoogleCrossChannelThoughtPolicy.PASSTHROUGH
    val toolCompat = (provider as? ProviderSetting.Google)?.builtInToolCompatMode ?: GoogleBuiltInToolCompatMode.STANDARD
    private val interactions = provider is ProviderSetting.Google && provider.usesInteractionsApi()
    val supportsBuiltInSearch = provider?.supportsBuiltInSearch != false
    private val builtInSearch = supportsBuiltInSearch && BuiltInTools.Search in model.tools

    fun allowsBuiltInTools(functionTools: Boolean) =
        interactions || !functionTools || toolCompat != GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS

    fun needsExternalSearch(enabled: Boolean, functionTools: Boolean = false) =
        enabled && (!builtInSearch || !allowsBuiltInTools(functionTools))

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
                VisualBookMode.IMAGE -> if (provider.useResponseApi) Book(BookLayout.RESPONSES_IMAGE, min, detail = "original")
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

// Resolve the wire protocol explicitly. A new account type need not use Responses.
fun ProviderSetting.usesResponsesApi(): Boolean = when (this) {
    is ProviderSetting.OpenAI -> useResponseApi
    is ProviderSetting.ChatGPT, is ProviderSetting.Grok -> true
    is ProviderSetting.Google, is ProviderSetting.Claude -> false
}

// Vertex AI 只有服务账号走 Interactions，且区域须为 global/us/eu，否则仍走 generateContent
private val VERTEX_INTERACTIONS_LOCATIONS = setOf("global", "us", "eu")

fun ProviderSetting.Google.usesInteractionsApi() = useInteractionsApi &&
    (!vertexAI || (useServiceAccount && location in VERTEX_INTERACTIONS_LOCATIONS))
