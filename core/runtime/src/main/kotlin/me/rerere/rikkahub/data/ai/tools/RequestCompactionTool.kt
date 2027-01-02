package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.currentCoroutineContext
import me.rerere.ai.agent.LocalInvocation
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.AgentCompaction
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.HandoffRange
import me.rerere.rikkahub.data.ai.context.incomplete
import kotlin.uuid.Uuid

const val REQUEST_COMPACTION = "request_compaction"
private const val ACCEPTED = "Handoff request accepted. This receipt alone does not confirm completion."
private const val DUPLICATE = "Skipped: a handoff was already requested in this batch."
private const val INVALID = "Not accepted. Use short reason and focus strings and an optional phase."
private const val MISSING = "Not accepted: closed phase unavailable or ambiguous on this branch."
private const val BLOCKED = "Skipped: session maintenance is disabled or no longer authorized."

internal fun compactionReceipt(text: String?) = when (text) {
    ACCEPTED, DUPLICATE, INVALID, MISSING -> text
    else -> BLOCKED
}

/** One local execution only. A durable tool receipt is not a job, even on approval or breakpoint resume. */
class RequestCompactionTool internal constructor() {
    val execution = Uuid.random().toString()
    private val receipt = listOf(UIMessagePart.Text(ACCEPTED))

    private class Pending(val call: SessionCall, val request: AgentCompaction) {
        var confirmed: UIMessage? = null
    }

    private var pending: Pending? = null
    val awaitingResult get() = pending?.let { it.confirmed == null } == true
    fun awaits(id: Uuid?) = pending?.let { it.confirmed == null && it.call.matches(id) } == true

    fun definition(binding: String, current: () -> Pair<ContextHistory, Uuid?>) = Tool(
        name = REQUEST_COMPACTION,
        description = """
            Request one paid handoff of older completed work before continuing this task. Use sparingly,
            not for routine chat. Acceptance is not completion. Do not retry on the same material.
            The current question, protected evidence and recent batches stay live. No new authorization.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(buildJsonObject {
                fun field(name: String, hint: String) = put(name, buildJsonObject {
                    put("type", "string")
                    put("description", hint)
                })
                field("reason", "Why a handoff is needed now (max 300 characters)")
                field("focus", "What the summary should preserve (max 600 characters)")
                field("phase", "Optional: latest or a specific closed session_state phase's end message UUID")
            }, required = listOf("reason", "focus"))
        },
        execute = { input ->
            val (history, replyId) = current()
            val call = SessionCall(history, replyId, REQUEST_COMPACTION, binding, input, currentCoroutineContext()[LocalInvocation])
            val args = input.jsonObject
            fun text(key: String, max: Int) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }
                ?.content?.takeIf { it.isNotBlank() && it.length <= max }?.trim()
            val reason = text("reason", 300)
            val focus = text("focus", 600)
            val phase = text("phase", 36)
            // A phase range addresses an answer, not a tool index. Don't guess between siblings.
            val end = phase?.let {
                val id = if (phase == "latest") history.work.phaseEnd?.branch?.last() else Uuid.parseOrNull(phase)
                id?.takeIf { it in history.work.addressablePhases }?.let { HandoffRange.Phase(it) }
            }
            when {
                !history.state.policy.canHandoff -> listOf(UIMessagePart.Text(BLOCKED))
                pending != null -> listOf(UIMessagePart.Text(DUPLICATE))
                reason == null || focus == null || phase == null && "phase" in args ||
                    args.keys.any { it !in setOf("reason", "focus", "phase") } -> listOf(UIMessagePart.Text(INVALID))
                phase != null && end == null -> listOf(UIMessagePart.Text(MISSING))
                else -> {
                    pending = Pending(call, AgentCompaction(reason, focus, end))
                    receipt
                }
            }
        },
    )

    internal fun committed(message: UIMessage, history: ContextHistory) {
        val entry = pending ?: return
        check(entry.call.confirmed(message, history, receipt)) { "Handoff request lost its execution scope" }
        entry.confirmed = history.committedReply
    }

    /** Only at prepareStep. Later siblings may have finished and notices may have been appended. */
    internal fun take(history: ContextHistory): AgentCompaction? {
        val entry = pending ?: return null
        val result = entry.confirmed ?: return null
        pending = null
        val reply = history.committedReply
        val through = entry.call.index + 1
        check(history.ids.take(entry.call.history.ids.size) == entry.call.history.ids &&
            reply.id == result.id && reply.stepCount == result.stepCount &&
            reply.parts.take(through) == result.parts.take(through) &&
            reply.getTools().none { it.isLocallyOwned && it.stepIndex == reply.stepCount && it.incomplete })
        return entry.request
    }
}
