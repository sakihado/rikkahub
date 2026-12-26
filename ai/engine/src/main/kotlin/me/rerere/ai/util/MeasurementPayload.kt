package me.rerere.ai.util

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isVisualBookPdfPart
import me.rerere.rikkahub.utils.JsonInstant

// A parsed Document remains beside its extracted text for the provider adapter. Only native PDFs
// and visual books add another payload. Use the same view for transport and token estimates.
fun List<UIMessage>.measurementPayload(target: ReplayTarget): MeasurementPayload =
    measurementPayload(target, null)

fun StepRequest.measurementPayload(target: ReplayTarget): MeasurementPayload =
    messages.measurementPayload(target, params)

private fun List<UIMessage>.measurementPayload(
    target: ReplayTarget,
    params: TextGenerationParams?,
): MeasurementPayload {
    val pdf = ProviderCapabilities.pdfMode(target.provider)
    fun payload(part: UIMessagePart): UIMessagePart? = when (part) {
        is UIMessagePart.Document -> part.takeIf {
            it.isVisualBookPdfPart() || pdf.accepts(it)
        }
        is UIMessagePart.Tool -> if (part.output.any { it is UIMessagePart.Document || it is UIMessagePart.Reasoning }) {
            part.copy(output = part.output.mapNotNull(::payload))
        } else part
        else -> part
    }
    var opaqueBytes = 0L
    val visible = target.project(this).map { message ->
        val counted = message.countedHistory(target) { opaqueBytes += it }
        if (counted.parts.none { it is UIMessagePart.Document || it is UIMessagePart.Tool }) counted
        else counted.mapRequestParts(::payload)
    }
    val schema = params?.measurementSchema(target.provider).orEmpty()
    val options = if (params == null || params.customBody.isEmpty()) "" else
        target.generationOverrides(params).takeUnless { it.isEmpty() }?.toString().orEmpty()
    // The fragment joins an existing object: replace the surrounding braces with a comma.
    val bodyFields = if (options.isEmpty()) 0L else options.toByteArray().size - 1L
    return MeasurementPayload(visible, schema, options, target, opaqueBytes + schema.toByteArray().size + bodyFields)
}

/** A counting view only. Dispatch still consumes the original StepRequest. */
class MeasurementPayload internal constructor(
    val messages: List<UIMessage>,
    val schema: String,
    val generationOptions: String,
    private val target: ReplayTarget,
    private val overhead: Long,
) {
    internal suspend fun size(files: RequestFiles, exact: Boolean): RequestSizeEstimate {
        val size = messages.countedBytes(target, files, exact)
        return size.copy(bytes = size.bytes + overhead)
    }

    suspend fun bodyBytes(files: RequestFiles, exact: Boolean): Long = size(files, exact).bytes + messages.size * 32L
}

// Preserve the schema encoding used for both token cost and the observed input prefix.
private fun TextGenerationParams.measurementSchema(provider: ProviderSetting?): String {
    val capabilities = ProviderCapabilities.resolve(provider, model)
    val functions = functionTools
    return buildString {
        for (tool in functions) {
            append(JsonPrimitive(tool.name)).append(' ').append(JsonPrimitive(tool.description)).append(' ')
            appendLine(JsonInstant.encodeToString(tool.parameters()))
        }
        capabilities.allowedBuiltIns(builtInTools, functions.isNotEmpty()).forEach { appendLine(it) }
    }
}
