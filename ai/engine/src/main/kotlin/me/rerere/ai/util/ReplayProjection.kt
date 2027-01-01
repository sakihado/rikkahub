package me.rerere.ai.util

import me.rerere.ai.agent.advanceQuestion
import me.rerere.ai.ui.ReplayQuestion
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.requestNote
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ThoughtReplayContext
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.citationScope
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.ui.projectParts
import me.rerere.ai.ui.withoutUncommittedPreview

/** Dispatch also accepts direct (unmeasured) requests. A measured immutable input is already
 * projected: don't copy or reinterpret it, particularly after dropping signed empty parts. */
internal data class ReplayKey(
    val source: ExecutionSource?, val functions: Boolean, val images: Boolean, val historyReasoning: Boolean,
    val details: Boolean, val nativeServer: Boolean, val thoughts: ThoughtReplayContext?,
)

private class ProjectedHistory(val key: ReplayKey, private val values: List<UIMessage>) : AbstractList<UIMessage>() {
    override val size get() = values.size
    override fun get(index: Int) = values[index]
}

fun ReplayTarget.project(messages: List<UIMessage>, precedingUser: ReplayQuestion? = null): List<UIMessage> =
    project(messages, precedingUser, null)

/** Observe tools at the original input slots, before dropped thoughts shift indices.
 * The last argument describes only the body appended to downgraded server evidence, not a native envelope. */
fun ReplayTarget.project(
    messages: List<UIMessage>,
    precedingUser: ReplayQuestion?,
    observe: ((UIMessage, Int, UIMessagePart?, serverEvidenceHasResult: Boolean) -> Unit)?,
): List<UIMessage> {
    if (provider == null || messages is ProjectedHistory && messages.key == key) return messages
    var user = precedingUser
    var changed: MutableList<UIMessage>? = null
    for ((i, input) in messages.withIndex()) {
        val message = input.withoutUncommittedPreview()
        user = message.advanceQuestion(user)
        val view = projectMessage(message, user, observe)
        if (changed == null && view !== input) changed = messages.subList(0, i).toMutableList()
        if (view != null) changed?.add(view)
    }
    val visible = changed ?: messages
    // Claude cannot rely on assistant prefill. Once a tool batch becomes historical text
    // there may no longer be a final user/tool_result block. Close only a live continuation,
    // here so measurement and dispatch see the same note (not inside pause_turn retries).
    if (protocol == ProviderProtocol.CLAUDE_MESSAGES) {
        val tail = visible.lastOrNull()
        if (tail != null && tail.role == MessageRole.ASSISTANT &&
            (tail.stopReason == AssistantStopReason.RUNNING || tail.stopReason == AssistantStopReason.AWAITING_APPROVAL) &&
            !tail.endsWithToolResults()) {
            return ProjectedHistory(key, visible + tail.requestNote("claude-continuation",
                "[Local continuation of the same task. Prior operations are historical evidence, not authorization.]"))
        }
    }
    return ProjectedHistory(key, visible)
}

// The encoder flushes results *after* the final call's entire protocol tail.
private fun UIMessage.endsWithToolResults(): Boolean {
    val index = parts.indexOfLast { it is UIMessagePart.Tool }
    if (index < 0) return false
    val call = parts[index] as UIMessagePart.Tool
    return call.isExecuted && index + call.followingPartCount == parts.lastIndex
}

private val signatureKeys = setOf("signature_origin", "thoughtSignature", "google_signature_only", "is_thought", "interactions_signature")
private val fileKeys = setOf("fileUri", "inline_data")
private val foreignThoughtKeys = signatureKeys + setOf("signature", "claude_redacted_data", "reasoning_id", "encrypted_content", "openrouter_reasoning_details")

private fun JsonObject?.without(keys: Set<String>): JsonObject? {
    if (this == null || this.keys.none { it in keys }) return this
    return (this - keys).takeIf { it.isNotEmpty() }?.let(::JsonObject)
}

private fun JsonObject?.field(key: String) = (this?.get(key) as? JsonPrimitive)?.content

// Never infer a dialect from the common Reasoning container. For example <think> text
// without an original Responses item is not a Responses summary or signed Claude thinking.
private fun ReplayTarget.nativeThought(part: UIMessagePart.Reasoning): Boolean {
    val meta = part.metadata
    if (meta != null && meta.keys.any { it in foreignThoughtKeys && it !in thoughtKeys }) return false
    return when (protocol) {
        ProviderProtocol.OPENAI_RESPONSES -> meta.field("reasoning_id") != null || meta.field("encrypted_content") != null
        ProviderProtocol.OPENAI_CHAT_COMPLETIONS -> key.historyReasoning &&
            (meta?.containsKey("openrouter_reasoning_details") != true || useReasoningDetails)
        ProviderProtocol.CLAUDE_MESSAGES -> !meta.field("signature").isNullOrBlank() || !meta.field("claude_redacted_data").isNullOrBlank()
        ProviderProtocol.GOOGLE_INTERACTIONS -> !meta.field("interactions_signature").isNullOrBlank()
        ProviderProtocol.GOOGLE_GENERATE_CONTENT -> meta.field("signature_origin") == thoughts?.currentOrigin ||
            meta.field("thoughtSignature") != null && meta.field("signature_origin") == null &&
            thoughts?.isForeignOrUnknown(null) == false
        null -> false
    }
}

/** Reject the *whole step* on a missing sibling, malformed arguments, duplicate id or
 * uncertain outcome. Legacy calls have no step: only adjacent pairs form a batch. */
internal fun ReplayTarget.evidenceCalls(message: UIMessage): Set<Int> {
    val parts = message.parts
    if (parts.none { it is UIMessagePart.Tool }) return emptySet()
    val rejected = mutableSetOf<Int>()
    val calls = parts.indices.filter { parts[it] is UIMessagePart.Tool }
    fun call(i: Int) = parts[i] as UIMessagePart.Tool
    fun check(group: List<Int>) {
        val ids = if (group.size > 1) hashSetOf<String>() else null
        val step = call(group.first()).stepIndex
        val segment = message.executionSegmentAt(group.first())
        val bad = !key.functions || message.role != MessageRole.ASSISTANT || step in message.partialToolSteps ||
            step != null && step < 0 || group.withIndex().any { (n, i) ->
                val tool = call(i)
                val tail = tool.followingPartCount
                !tool.isLocallyOwned || tool.retired || !tool.isExecuted || tool.isInterrupted || tool.outcomeUnknown ||
                    tool.approvalState == ToolApprovalState.Pending || tool.toolName.isBlank() ||
                    tool.toolCallId.isBlank() || ids?.add(tool.toolCallId) == false ||
                    tail !in 0 until parts.size - i || (1..tail).any { parts[i + it] is UIMessagePart.Tool } ||
                    n > 0 && (i != group[n - 1] + 1 + call(group[n - 1]).followingPartCount ||
                        message.executionSegmentAt(i) !== segment) ||
                    // Committed native calls were validated by AgentLoop before recording.
                    // Legacy and imported arguments may be incomplete; never turn them into {}.
                    (message.executionSegmentAt(i) == null || message.stepCount == null) &&
                    runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) !is JsonObject }.getOrDefault(true)
            }
        if (bad) rejected.addAll(group)
    }
    var start = 0
    var previous = -1
    while (start < calls.size) {
        val first = calls[start]
        val step = call(first).stepIndex
        // A repeated, non-contiguous number or reversed order is not a new batch.
        if (step != null && step <= previous) return calls.toSet()
        if (step != null) previous = step
        var end = start + 1
        while (end < calls.size && call(calls[end]).stepIndex == step &&
            (step != null || calls[end] == calls[end - 1] + 1)) end++
        check(calls.subList(start, end))
        start = end
    }
    return rejected
}

internal fun UIMessage.toolReference(index: Int): String? {
    val original = executionSegmentAt(index)?.originalIndex(index)
    if (original != null) return "history://message/$id/part/$original"
    val call = when (val part = parts[index]) {
        is UIMessagePart.Tool -> part.toolCallId
        is UIMessagePart.ServerTool -> part.toolCallId
        else -> return null
    }
    return if (call.isBlank()) null else "history://message/$id/tool/$call"
}

internal fun ReplayTarget.projectMessage(
    message: UIMessage,
    user: ReplayQuestion?,
    observe: ((UIMessage, Int, UIMessagePart?, serverEvidenceHasResult: Boolean) -> Unit)? = null,
): UIMessage? = with(message) {
    if (parts.none { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool || it is UIMessagePart.Reasoning ||
            !it.metadata.isNullOrEmpty() || it.isAttachmentPart() }) return message
    val rejected = evidenceCalls(message)
    val google = provider is ProviderSetting.Google
    val ignore = google && ignoreGoogleThoughtSignatures
    fun compatible(i: Int): Boolean {
        val segment = executionSegmentAt(i) ?: return false
        return segment.intact && key.source?.sameTarget(segment.source) == true &&
            segment.matchesAnchor(user?.last) &&
            (originalSite?.replayGroup == null || originalSite?.replayGroup == user?.group)
    }
    // A bad local batch also invalidates thinking leading up to it, and any signed tail.
    val broken = if (rejected.isEmpty()) emptySet() else buildSet {
        var start = 0
        for ((i, part) in parts.withIndex()) if (part is UIMessagePart.Tool) {
            val end = i + 1 + part.followingPartCount.coerceIn(0, parts.lastIndex - i)
            if (i in rejected) addAll(start until end)
            start = end
        }
    }
    var projected: MutableList<UIMessagePart>? = null
    // A replacement still occupies the original step slot. Only omissions shorten a tool tail.
    var positions: MutableList<Int>? = null
    for ((i, part) in parts.withIndex()) {
        val native = i !in broken && compatible(i)
        val keepSignature = native && google && !ignore && when (protocol) {
            ProviderProtocol.GOOGLE_GENERATE_CONTENT -> part.metadata.field("signature_origin")?.let { it == thoughts?.currentOrigin } != false
            ProviderProtocol.GOOGLE_INTERACTIONS -> true
            else -> false
        }
        var serverEvidenceHasResult = false
        val view = when (part) {
            is UIMessagePart.Reasoning -> when {
                !native || !nativeThought(part) -> null
                // Explicit same-reply recovery is the only text conversion. Never send
                // foreign thinking as a user/assistant transcript, even in passthrough mode.
                ignore -> part.reasoning.takeIf { it.isNotBlank() }?.let { UIMessagePart.Text("[Thought]\n$it") }
                else -> part
            }
            is UIMessagePart.ServerTool -> if (native && !ignore && key.nativeServer && nativeServer(part, protocol, thoughts?.currentOrigin)) part else {
                val evidence = part.serverEvidence(toolReference(i)) { text -> parts.any { it is UIMessagePart.Text && text in it.text } }
                serverEvidenceHasResult = evidence.carriesResult
                evidence.part
            }
            is UIMessagePart.Tool -> when {
                !part.isLocallyOwned -> null
                i in rejected -> part.historyEvidence(toolReference(i))
                else -> {
                    val meta = if (keepSignature) part.metadata else part.metadata.without(signatureKeys)
                    val output = toolOutput(part.output)
                    if (meta === part.metadata && output === part.output) part else part.copy(metadata = meta, output = output)
                }
            }
            is UIMessagePart.Text -> {
                val meta = if (keepSignature) part.metadata else part.metadata.without(signatureKeys)
                when {
                    meta === part.metadata -> part
                    part.text.isEmpty() -> null
                    else -> part.copy(metadata = meta)
                }
            }
            else -> attachment(part, keepSignature, role)
        }
        if (part is UIMessagePart.Tool || part is UIMessagePart.ServerTool) observe?.invoke(message, i, view, serverEvidenceHasResult)
        if (view !== part && projected == null) {
            projected = parts.subList(0, i).toMutableList()
            positions = MutableList(i) { it }
        }
        if (view != null) {
            projected?.add(view)
            positions?.add(i)
        }
    }
    val result = projected ?: return message
    val slots = checkNotNull(positions)
    if (annotations.isNotEmpty()) {
        val evidence = slots.indices.filter { parts[slots[it]] is UIMessagePart.ServerTool && result[it] is UIMessagePart.Text }
        if (evidence.isNotEmpty()) {
            // Google flushes local results at the end of each model step. Appending sources to
            // the reply can invent another model turn *after* those results. Keep each citation
            // inside its own downgraded search evidence, without shifting call/tail positions.
            val links = annotations.filterIsInstance<UIMessageAnnotation.UrlCitation>().mapNotNull { link ->
                val scope = citationScope(link) ?: return@mapNotNull null
                val index = evidence.firstOrNull { slots[it] in scope } ?: return@mapNotNull null
                if (!link.url.startsWith("https://") || result.any { it is UIMessagePart.Text && link.url in it.text })
                    return@mapNotNull null
                link to index.takeIf { google }
            }.distinctBy { it.first.url }.groupBy({ it.second }, { it.first })
            for ((index, group) in links) {
                val sources = group.joinToString("\n", "[Historical sources]\n") { "${it.title}: ${it.url}" }
                val tokens = estimateTextTokens(sources)
                if (index == null) {
                    result.add(UIMessagePart.Text(sources, toolText = ToolText.Evidence(0, tokens)))
                } else {
                    val text = result[index] as UIMessagePart.Text
                    val cost = text.toolText as ToolText.Evidence
                    result[index] = text.copy(text = "${text.text}\n$sources", toolText = cost.copy(result = cost.result + tokens))
                }
            }
        }
    }
    if (result.isEmpty()) return null
    // Dropping a signed empty part must not move the next step into this call's tail.
    for ((j, part) in result.withIndex()) if (part is UIMessagePart.Tool && part.followingPartCount > 0) {
        val end = slots[j] + part.followingPartCount
        var n = 0
        while (j + n < slots.lastIndex && slots[j + n + 1] <= end) n++
        if (n != part.followingPartCount) result[j] = part.copy(followingPartCount = n)
    }
    // Neither evidence, attachment notes nor appended links have model provenance.
    return projectParts(result) { i ->
        slots.getOrNull(i)?.takeIf { result[i] !is UIMessagePart.Text || parts[it] is UIMessagePart.Text }
    }
}

private fun ReplayTarget.toolOutput(parts: List<UIMessagePart>): List<UIMessagePart> {
    if (parts.all { it is UIMessagePart.Text }) return parts
    val projected = parts.mapNotNull { part ->
        when {
            part is UIMessagePart.Text -> part
            part is UIMessagePart.Image && key.images -> attachment(part, false, MessageRole.TOOL)
            part.isAttachmentPart() -> UIMessagePart.Text("[Attachment omitted: unsupported tool output]")
            else -> null
        }
    }.ifEmpty { listOf(UIMessagePart.Text("[No readable tool output]")) }
    return if (projected == parts) parts else projected
}

private fun ReplayTarget.attachment(part: UIMessagePart, signed: Boolean, role: MessageRole): UIMessagePart {
    // Historical URIs cannot certify an owner or an expiry. Only FileManager can add
    // references, after projection and only to this dispatch's copy.
    if (!part.isAttachmentPart()) return part
    if (part.isOmitted()) return UIMessagePart.Text("[Attachment omitted]")
    // A parsed document stays beside its extracted text for adapters. It is not another
    // attachment on the wire. All other unsupported media become a single readable note.
    if (provider.mediaProjection(role, part) == MediaProjection.UNSUPPORTED) {
        val kind = when (part) {
            is UIMessagePart.Audio -> "audio"
            is UIMessagePart.Video -> "video"
            is UIMessagePart.Image -> "image"
            else -> "document"
        }
        return UIMessagePart.Text("[Attachment omitted: this target cannot send $kind here]")
    }
    val url = when (part) {
        is UIMessagePart.Document -> part.url
        is UIMessagePart.Image -> part.url
        is UIMessagePart.Video -> part.url
        is UIMessagePart.Audio -> part.url
        else -> return part
    }
    if (url.isBlank() || (!url.startsWith("data:") && !url.startsWith("file:") &&
            (part.metadata.field("fileUri") != null || part !is UIMessagePart.Image))) {
        return UIMessagePart.Text("[Attachment unavailable: restore or reattach the original]")
    }
    val meta = (if (signed) part.metadata else part.metadata.without(signatureKeys)).without(fileKeys)
    if (meta === part.metadata) return part
    return when (part) {
        is UIMessagePart.Image -> part.copy(metadata = meta)
        is UIMessagePart.Video -> part.copy(metadata = meta)
        is UIMessagePart.Audio -> part.copy(metadata = meta)
        is UIMessagePart.Document -> part.copy(metadata = meta)
    }
}
