package me.rerere.ai.util

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.activeClientCompat
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

/** History or a removable slice: retain replay-specific content, never request-wide overhead. */
fun List<UIMessage>.measurementPayload(target: ReplayTarget): MeasurementPayload =
    measurementPayload(target, null)

fun StepRequest.measurementPayload(target: ReplayTarget): MeasurementPayload =
    messages.measurementPayload(target, params)

private fun List<UIMessage>.measurementPayload(
    target: ReplayTarget,
    params: TextGenerationParams?,
): MeasurementPayload {
    var opaqueBytes = 0L
    val projected = target.project(this).let { base ->
        // Only a full StepRequest (including a separate summary) pays this once. The replay
        // target alone also exists for individual slices, where none of it can be released.
        if (params != null && target.provider?.activeClientCompat == ClientCompatProfile.CLAUDE_CODE) {
            base.withClaudeCodeSystemPreamble(target.provider.id, params.sessionId) { opaqueBytes += it }
        } else {
            base
        }
    }
    // A parsed Document remains beside its extracted text for the provider adapter. Only native PDFs
    // and visual books add another payload. Use the same view for transport and token estimates.
    val visible = projected.map { message ->
        val counted = message.countedHistory(target) { opaqueBytes += it }
        fun native(part: UIMessagePart) = part !is UIMessagePart.Document ||
            target.provider.mediaProjection(message.role, part) == MediaProjection.NATIVE
        counted.mapRequestParts { _, part ->
            when {
                !native(part) -> null
                part is UIMessagePart.Tool && target.provider == null && !part.output.all(::native) ->
                    part.copy(output = part.output.filter(::native))
                else -> part
            }
        }
    }
    val fields = params?.let(target::toolDeclarations)
    val schema = when {
        fields == null -> params?.measurementSchema(target.provider).orEmpty()
        fields.isEmpty() -> ""
        else -> fields.toString()
    }
    val options = if (params == null || params.customBody.isEmpty()) "" else
        target.generationOverrides(params).takeUnless { it.isEmpty() }?.toString().orEmpty()
    // The fragment joins an existing object: replace the surrounding braces with a comma.
    fun String.fragmentBytes() = if (isEmpty()) 0 else toByteArray().size - 1
    val schemaBytes = if (fields == null) schema.toByteArray().size else schema.fragmentBytes()
    return MeasurementPayload(visible, schema, options, target, opaqueBytes + schemaBytes + options.fragmentBytes())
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

    suspend fun bodyBytes(files: RequestFiles, exact: Boolean): Long = size(files, exact).bytes + messages.historyFrames() * 32L
}

/** Preserve the history framing allowance across a run of response rows in one answer.
 * Calls and results are priced separately. A real intervening input starts another frame. */
fun List<UIMessage>.historyFrames(): Int = indices.count { i ->
    val current = this[i]
    val site = current.originalSite
    i == 0 || site == null || current.role != MessageRole.ASSISTANT || this[i - 1].role != MessageRole.ASSISTANT ||
        this[i - 1].originalSite?.candidateId != site.candidateId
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

private fun List<UIMessage>.withClaudeCodeSystemPreamble(
    providerId: kotlin.uuid.Uuid,
    sessionId: String?,
    addOpaqueBytes: (Long) -> Unit,
): List<UIMessage> {
    val metadataBytes = """"metadata":{"user_id":"${ClientCompatRegistry.claudeCodeMetadataUserId(providerId, sessionId)}"},"""
        .toByteArray().size.toLong()
    addOpaqueBytes(metadataBytes)
    val preamble = UIMessagePart.Text(ClientCompatRegistry.CLAUDE_CODE_SYSTEM_PROMPT)
    val sysIdx = indexOfFirst { it.role == MessageRole.SYSTEM }
    return if (sysIdx >= 0) {
        toMutableList().apply {
            val sys = this[sysIdx]
            this[sysIdx] = sys.copy(parts = listOf(preamble) + sys.parts)
        }
    } else {
        listOf(UIMessage(id = kotlin.uuid.Uuid.NIL, role = MessageRole.SYSTEM, parts = listOf(preamble))) + this
    }
}
