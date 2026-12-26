package me.rerere.ai.util

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderProtocol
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
    val visible = map { message ->
        val parts = message.historyPayloads(target) { opaqueBytes += it }.mapNotNull(::payload)
        if (parts == message.parts) message else message.copy(parts = parts)
    }
    val schema = params?.measurementSchema(target.provider).orEmpty()
    val bodyFields = params?.customBody?.sumOf {
        it.key.toByteArray().size.toLong() + it.value.toString().toByteArray().size + 4
    } ?: 0L
    return MeasurementPayload(visible, schema, target, opaqueBytes + schema.toByteArray().size + bodyFields)
}

/** A counting view only. Dispatch still consumes the original StepRequest. */
class MeasurementPayload internal constructor(
    val messages: List<UIMessage>,
    val schema: String,
    private val target: ReplayTarget,
    private val overhead: Long,
) {
    suspend fun bodyBytes(files: RequestFiles, exact: Boolean): Long =
        overhead + messages.estimateRequestBytes(target, files, exact).bytes + messages.size * 32L
}

// Preserve the schema encoding used for both token cost and the observed input prefix.
private fun TextGenerationParams.measurementSchema(provider: ProviderSetting?): String {
    val capabilities = ProviderCapabilities.resolve(provider, model)
    val functions = tools.takeIf { ModelAbility.TOOL in model.abilities }.orEmpty()
    return buildString {
        for (tool in functions) {
            append(JsonPrimitive(tool.name)).append(' ').append(JsonPrimitive(tool.description)).append(' ')
            appendLine(JsonInstant.encodeToString(tool.parameters()))
        }
        if (capabilities.allowsBuiltInTools(functions.isNotEmpty()) &&
            capabilities.protocol != ProviderProtocol.OPENAI_CHAT_COMPLETIONS) {
            builtInTools.forEach { appendLine(it) }
        }
    }
}
