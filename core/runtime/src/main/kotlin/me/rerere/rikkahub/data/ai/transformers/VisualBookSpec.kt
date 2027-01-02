package me.rerere.rikkahub.data.ai.transformers
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderCapabilities.BookLayout
import me.rerere.ai.provider.GoogleVisualTextPdfResolution
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isOmitted

const val DEFAULT_BOOK_THRESHOLD = 200_000

enum class VisualBookOutputFormat {
    VECTOR_PDF,
    BITMAP_PDF,
    PNG_IMAGES,
}

data class VisualBookLayoutProfile(
    val id: String,
    val format: VisualBookOutputFormat,
    val pageWidth: Int,
    val pageHeight: Int,
    val columns: Int,
    val bodyFontSize: Float,
    val headingFontSize: Float,
    val headerFontSize: Float,
    val lineHeight: Float,
    val marginX: Float,
    val columnGap: Float,
    val headerBaselineY: Float,
    val headerRuleY: Float,
    val bodyTopY: Float,
    val bodyBottomY: Float,
    val maxPagesPerFile: Int = 500,
    val pdfDpiScale: Float = 1.0f,
) {
    /**
     * Exact rendering & packaging signature used alongside source file MD5 for deduplicated caching,
     * ensuring different output formats (vector PDF vs bitmap PDF vs PNG), layouts, or volume page caps
     * never collide on disk.
     */
    fun cacheSignature(): String =
        "$id|${format.name}|${pageWidth}x$pageHeight|cols=$columns|" +
            "fonts=$bodyFontSize/$headingFontSize/$headerFontSize/$lineHeight|" +
            "box=$marginX/$columnGap/$headerBaselineY/$headerRuleY/$bodyTopY/$bodyBottomY|" +
            "maxPages=$maxPagesPerFile|dpi=$pdfDpiScale"
}

data class VisualBookSpec(
    val profile: VisualBookLayoutProfile,
    val minSourceChars: Int = DEFAULT_BOOK_THRESHOLD,
    val googleResolution: GoogleVisualTextPdfResolution? = null,
    val openAiDetail: String? = null,
    val useGemini4PageImageLayer: Boolean = false,
)

object VisualBookProfiles {
    // Keep exact v2 layout ID so existing cached vector PDFs continue to hit cache seamlessly.
    val GOOGLE_VECTOR_PDF = VisualBookLayoutProfile(
        id = "dual-column-topdown-v2",
        format = VisualBookOutputFormat.VECTOR_PDF,
        pageWidth = 612,
        pageHeight = 792,
        columns = 2,
        bodyFontSize = 11.2f,
        headingFontSize = 11.8f,
        headerFontSize = 10.4f,
        lineHeight = 15.0f,
        marginX = 20f,
        columnGap = 20f,
        headerBaselineY = 23f,
        headerRuleY = 31f,
        bodyTopY = 38f,
        bodyBottomY = 774f,
        maxPagesPerFile = 500,
    )

    // 768x1000 dual-column 1-bit zero-text-layer PDF (~240 pages/vol ≈ 7.5 MB < 15 MB inline limit).
    val GOOGLE_BITMAP_PDF = VisualBookLayoutProfile(
        id = "google-bitmap-pdf-768x1000-2col-v1",
        format = VisualBookOutputFormat.BITMAP_PDF,
        pageWidth = 768,
        pageHeight = 1000,
        columns = 2,
        bodyFontSize = 14.2f,
        headingFontSize = 15.0f,
        headerFontSize = 13.0f,
        lineHeight = 18.8f,
        marginX = 22f,
        columnGap = 22f,
        headerBaselineY = 22f,
        headerRuleY = 30f,
        bodyTopY = 38f,
        bodyBottomY = 980f,
        maxPagesPerFile = 240,
        pdfDpiScale = 1.25f,
    )

    // 1152x1536 3-column 1-bit PNG (~3,300 chars/image; 1M chars ≈ 300 images ≈ 16 MB; fits Claude 600-image cap).
    val THREE_COL_PNG_1152 = VisualBookLayoutProfile(
        id = "png-1bit-1152x1536-3col-v1",
        format = VisualBookOutputFormat.PNG_IMAGES,
        pageWidth = 1152,
        pageHeight = 1536,
        columns = 3,
        bodyFontSize = 14.0f,
        headingFontSize = 14.8f,
        headerFontSize = 13.2f,
        lineHeight = 18.2f,
        marginX = 20f,
        columnGap = 18f,
        headerBaselineY = 22f,
        headerRuleY = 30f,
        bodyTopY = 38f,
        bodyBottomY = 1516f,
    )

    // OpenAI Chat Completions zero-downscale tall dual-column 1-bit PNG (short side = 768px -> 0 scaling under detail:high).
    val OPENAI_CHAT_PNG_768x2048 = VisualBookLayoutProfile(
        id = "png-1bit-768x2048-2col-v1",
        format = VisualBookOutputFormat.PNG_IMAGES,
        pageWidth = 768,
        pageHeight = 2048,
        columns = 2,
        bodyFontSize = 14.0f,
        headingFontSize = 14.8f,
        headerFontSize = 13.2f,
        lineHeight = 18.0f,
        marginX = 20f,
        columnGap = 20f,
        headerBaselineY = 22f,
        headerRuleY = 30f,
        bodyTopY = 38f,
        bodyBottomY = 2028f,
    )

    // OpenAI Responses API 4-column 1-bit PNG paired with detail:"original" (~6,400 chars/image; 1M chars ≈ 155 images ≈ 15.3 MB).
    val OPENAI_RESPONSES_PNG_1536x2048 = VisualBookLayoutProfile(
        id = "png-1bit-1536x2048-4col-v1",
        format = VisualBookOutputFormat.PNG_IMAGES,
        pageWidth = 1536,
        pageHeight = 2048,
        columns = 4,
        bodyFontSize = 13.5f,
        headingFontSize = 14.2f,
        headerFontSize = 13.0f,
        lineHeight = 17.4f,
        marginX = 20f,
        columnGap = 16f,
        headerBaselineY = 22f,
        headerRuleY = 30f,
        bodyTopY = 38f,
        bodyBottomY = 2028f,
    )

    // OpenAI 1-bit zero-text-layer PDF with 180 DPI scaled MediaBox (460.8 x 614.4 pt) to prevent 4x raster oversampling.
    // Split into <=120-page volumes because OpenAI's server-side PDF pipeline renders at most 150 page images per single PDF file.
    val OPENAI_BITMAP_PDF_1152x1536 = VisualBookLayoutProfile(
        id = "openai-bitmap-pdf-1152x1536-3col-120p-v2",
        format = VisualBookOutputFormat.BITMAP_PDF,
        pageWidth = 1152,
        pageHeight = 1536,
        columns = 3,
        bodyFontSize = 14.0f,
        headingFontSize = 14.8f,
        headerFontSize = 13.2f,
        lineHeight = 18.2f,
        marginX = 20f,
        columnGap = 18f,
        headerBaselineY = 22f,
        headerRuleY = 30f,
        bodyTopY = 38f,
        bodyBottomY = 1516f,
        maxPagesPerFile = 120,
        pdfDpiScale = 2.5f,
    )

    // Claude 1-bit zero-text-layer PDF capped at 95 pages/volume to respect Anthropic's 100-page-per-PDF block limit.
    val CLAUDE_BITMAP_PDF_1152x1536 = OPENAI_BITMAP_PDF_1152x1536.copy(
        id = "claude-bitmap-pdf-1152x1536-3col-95p-v1",
        maxPagesPerFile = 95,
    )
}

fun resolveVisualBookSpec(provider: ProviderSetting?, model: Model): VisualBookSpec? =
    ProviderCapabilities.resolve(provider, model).book?.renderSpec()

internal fun ProviderCapabilities.Book.renderSpec() = VisualBookSpec(
    profile = when (layout) {
        BookLayout.GOOGLE_VECTOR -> VisualBookProfiles.GOOGLE_VECTOR_PDF
        BookLayout.GOOGLE_BITMAP -> VisualBookProfiles.GOOGLE_BITMAP_PDF
        BookLayout.IMAGE -> VisualBookProfiles.THREE_COL_PNG_1152
        BookLayout.RESPONSES_IMAGE -> VisualBookProfiles.OPENAI_RESPONSES_PNG_1536x2048
        BookLayout.CHAT_IMAGE -> VisualBookProfiles.OPENAI_CHAT_PNG_768x2048
        BookLayout.OPENAI_BITMAP -> VisualBookProfiles.OPENAI_BITMAP_PDF_1152x1536
        BookLayout.CLAUDE_BITMAP -> VisualBookProfiles.CLAUDE_BITMAP_PDF_1152x1536
    },
    minSourceChars = minChars,
    googleResolution = resolution,
    openAiDetail = detail,
    useGemini4PageImageLayer = layout == BookLayout.GOOGLE_VECTOR,
)

fun shouldUseVisualTextPdf(provider: ProviderSetting?, model: Model): Boolean =
    resolveVisualBookSpec(provider, model) != null

fun UIMessagePart.Document.isVisualBookCandidateFormat(): Boolean =
    !isOmitted() && (
        fileName.endsWith(".txt", ignoreCase = true) ||
            fileName.endsWith(".epub", ignoreCase = true) ||
            mime.equals("text/plain", ignoreCase = true) ||
            mime.equals("application/epub+zip", ignoreCase = true)
        )
