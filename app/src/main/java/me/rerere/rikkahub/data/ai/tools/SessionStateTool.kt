package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.context.answerOrInput
import me.rerere.rikkahub.data.ai.context.personalInput
import kotlinx.coroutines.currentCoroutineContext
import me.rerere.ai.agent.LocalInvocation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.core.beforeToolEffect
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ACTIVE_LIMIT
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.lacksFinalResult
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal const val SESSION_STATE = "session_state"
private const val ACCEPTED = "Session change accepted."
private const val VIEW = "See current session snapshot."
private const val EMPTY = "Working memory available; empty. Use update to write."
private const val FULL = "Release an older reference first"
private const val MISSING = "Unavailable or ambiguous ref"
private const val DECISION = "Use a user decision source, or proposed instead"
private const val INVALID = "No confirmed session change. Check action, short fields and visible source refs."

// Accept both structured negative receipts and old errors with a trace. Never forward the
// raw error, arguments or prior note contents. Unknown and interrupted operations stay uncertain.
private fun rejectionHint(text: String?): String {
    if (text == null || !text.startsWith('{')) return INVALID
    val payload = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull()
    val error = (payload?.get("error") as? JsonPrimitive)?.content ?: return INVALID
    return when (error.substringBefore('\n').removePrefix("[java.lang.IllegalArgumentException] ")) {
        FULL -> "Not changed. $FULL (limit $ACTIVE_LIMIT)."
        MISSING -> "Not changed. $MISSING; search conversation_history for a current ref."
        DECISION -> "Not changed. $DECISION."
        else -> INVALID
    }
}

internal val UIMessagePart.Tool.isSessionTool get() = toolName == SESSION_STATE || toolName == REQUEST_COMPACTION

/** Keep the protocol pair, not a second copy of a note or handoff instructions. Never echo arbitrary output. */
internal fun UIMessagePart.sessionReceipt(): UIMessagePart {
    if (this !is UIMessagePart.Tool || !isSessionTool) return this
    val text = (output.singleOrNull() as? UIMessagePart.Text)?.text
    val receipt = if (toolName == REQUEST_COMPACTION) compactionReceipt(text) else when (text) {
        ACCEPTED -> ACCEPTED
        VIEW -> VIEW
        EMPTY -> EMPTY
        else -> rejectionHint(text)
    }
    return copy(input = "{}", output = if (isExecuted) listOf(UIMessagePart.Text(receipt)) else emptyList())
}

/** The exclusive executor's start barrier identifies the exact call, even with duplicate provider IDs. */
internal class SessionCall(
    val history: ContextHistory, replyId: Uuid?, name: String, binding: String, input: JsonElement,
    private val invocation: LocalInvocation?,
) {
    private val reply = history.committedReply
    val index: Int

    init {
        check(reply.answerOrInput == replyId && reply.role == MessageRole.ASSISTANT)
        index = reply.parts.indices.single { i ->
            val call = reply.parts[i] as? UIMessagePart.Tool ?: return@single false
            val owned = if (invocation == null) call.needsLocalHandling else
                invocation.replyId == reply.answerOrInput && call.isLocallyOwned && call.interactionId == invocation.callId.toString()
            owned && call.toolName == name && call.executionScope == binding &&
                call.startedAt != null && call.outcomeUnknown && !call.isInterrupted &&
                (call.approvalState == ToolApprovalState.Auto || call.approvalState == ToolApprovalState.Approved) &&
                call.inputAsJson() == input
        }
    }

    fun confirmed(message: UIMessage, live: ContextHistory, receipt: List<UIMessagePart>): Boolean {
        val call = reply.parts[index] as UIMessagePart.Tool
        val current = live.committedReply
        val result = current.parts.getOrNull(index) as? UIMessagePart.Tool ?: return false
        return message.id == reply.id && current.id == reply.id && current.parts == message.parts &&
            message.parts.size == message.committedPartCount &&
            live.original.dropLast(1) == history.original.dropLast(1) &&
            live.state.copy(policy = history.state.policy) == history.state &&
            result.finishedAt != null &&
            result == call.copy(output = receipt, outcomeUnknown = false, finishedAt = result.finishedAt,
                retired = invocation == null && call.retired) &&
            current.parts.take(index) == reply.parts.take(index)
    }
}

/** One exclusive local executor. No transcript scanning on load, continuation or replay. */
internal class SessionStateTool {
    private class Pending(
        val call: SessionCall,
        val patch: WorkPatch,
        val receipt: List<UIMessagePart>,
    )

    private var pending: Pending? = null
    val awaitingResult get() = pending != null

    fun definition(binding: String, current: () -> Pair<ContextHistory, Uuid?>) = Tool(
        name = SESSION_STATE,
        description = """
            临时记忆 / 会话工作笔记 (session working memory): persists across turns on this branch, not files
            or memory_* long-term memory. Use directly when asked to test/view/record, or at milestones.
            view works even when empty. update patches named fields (empty clears); confirmed needs user evidence.
            Accepted means staged; check the next committed snapshot. Errors do not confirm a change.
            Independently activate key designs, code or unresolved errors needed across steps, not every read.
            release lowers priority; neither pins. end_phase clears agent notes and refs, not user agreements;
            no summary or permission granted.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        for (action in listOf("view", "update", "activate", "release", "end_phase")) add(JsonPrimitive(action))
                    })
                })
                for (key in listOf("goal", "progress", "confirmed", "proposed", "open", "source", "ref")) {
                    put(key, buildJsonObject {
                        put("type", "string")
                        put("description", when (key) {
                            "source" -> "For confirmed: last_user, user message ref or answered ask_user ref"
                            "ref" -> "Comma-separated evidence refs (12 active max). Also call:<unique tool call ID> or path:<unique read path>"
                            else -> "Update $key (max 600 characters)"
                        })
                    })
                }
            }, required = listOf("action"))
        },
        execute = { input ->
            val (history, replyId) = current()
            val call = SessionCall(history, replyId, SESSION_STATE, binding, input, currentCoroutineContext()[LocalInvocation])
            val patch = beforeToolEffect(INVALID) { history.patch(input.jsonObject) }
            if (patch == null) {
                // The actual view is supplied once by the next measured request, never duplicated into history.
                listOf(UIMessagePart.Text(if (history.work.prompt() == null) EMPTY else VIEW))
            } else {
                check(pending == null)
                val receipt = listOf(UIMessagePart.Text(ACCEPTED))
                pending = Pending(call, patch, receipt)
                receipt
            }
        },
    )

    /** Called after each successful checkpoint, including those that do not increment stepCount. */
    fun committed(message: UIMessage, history: ContextHistory): WorkChange? {
        val before = pending ?: return null
        pending = null
        if (!before.call.confirmed(message, history, before.receipt)) return null
        val count = before.call.index + 1
        return WorkChange(history.ids, count, history.workSources.version(count) ?: return null, before.patch)
    }
}

private fun ContextHistory.patch(args: JsonObject): WorkPatch? {
    fun field(name: String): String? {
        val value = args[name] ?: return null
        require(value is JsonPrimitive && value.isString && value.content.length <= 600) { "Expected short text for $name" }
        return value.content.trim()
    }
    fun resolve(value: String?, decision: Boolean = false): String {
        val ref = if (value == "last_user") modelBranch.lastOrNull {
            it.personalInput
        }?.bodyRef() else value
        if (ref.isNullOrBlank()) throw ToolFailure(MISSING)
        val item = modelBranch.evidence(textParts = ref.startsWith("p:")).singleOrNull {
            when {
                !decision && ref.startsWith("call:") && ref.length > 5 -> {
                    val source = it.source()
                    val tool = source.partIndex?.let { i -> byId.getValue(source.messageId).parts[i] }
                    tool is UIMessagePart.Tool && tool.toolCallId == ref.drop(5)
                }
                !decision && ref.startsWith("path:") -> it.name == "workspace_read_file" && it.path == ref.drop(5)
                else -> it.matches(ref)
            }
        } ?: throw ToolFailure(MISSING)
        val source = item.source()
        val message = byId.getValue(source.messageId)
        val part = source.partIndex?.let { message.parts[it] }
        require(item.name !in setOf(SESSION_STATE, "conversation_history"))
        require(part?.lacksFinalResult != true || item.userAnswer != null)
        if (decision && item.userAnswer == null && (part != null || !message.personalInput)) {
            throw ToolFailure(DECISION)
        }
        return item.ref
    }
    return when (field("action")) {
        "view" -> null
        "update" -> {
            require(args.keys.all { it in setOf("action", "goal", "progress", "confirmed", "source", "proposed", "open") })
            val confirmed = field("confirmed")
            WorkPatch(
                goal = field("goal"), progress = field("progress"), confirmed = confirmed,
                source = if (confirmed.isNullOrEmpty()) null else resolve(field("source"), decision = true),
                proposed = field("proposed"), open = field("open"),
            ).also { require(it != WorkPatch()) { "No state fields" } }
        }
        "activate", "release" -> {
            val refs = field("ref")?.split(',') ?: throw ToolFailure(MISSING)
            if (refs.size > ACTIVE_LIMIT) throw ToolFailure(FULL)
            val canonical = refs.map { resolve(it.trim()) }.distinct()
            val value = canonical.joinToString(",")
            if (field("action") == "release") WorkPatch(release = value) else {
                if ((work.active + canonical).size > ACTIVE_LIMIT) throw ToolFailure(FULL)
                WorkPatch(activate = value)
            }
        }
        "end_phase" -> WorkPatch(endPhase = true)
        else -> error("Unsupported session action")
    }
}
