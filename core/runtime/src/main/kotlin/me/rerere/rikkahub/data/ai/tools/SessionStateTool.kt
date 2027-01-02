package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.LocalInvocation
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
import me.rerere.rikkahub.data.ai.context.ContextResearch
import me.rerere.rikkahub.data.ai.context.answerOrInput
import me.rerere.rikkahub.data.ai.context.bodyText
import me.rerere.rikkahub.data.ai.context.independentOpening
import me.rerere.rikkahub.data.ai.context.lacksFinalResult
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.context.recoverable
import me.rerere.rikkahub.data.ai.history.HistoryEvidence
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkDecision
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.utils.JsonInstant

const val SESSION_STATE = "session_state"
internal val sessionActions = listOf("view", "update", "activate", "release", "processed", "end_phase", "decide", "revoke", "expire")
private const val ACCEPTED = "Session change accepted."
private const val VIEW = "See current session snapshot."
private const val EMPTY = "Working memory available; empty. Use update to write."
private const val FULL = "Release an older reference first"
private const val MISSING = "Unavailable or ambiguous ref"
private const val SOURCE_REQUIRED = "Missing source. Cite a user message or answered ask_user; use source=\"last_user\" " +
    "only if the latest user message supports it. For update without evidence, omit confirmed"
private const val DECISION = "Use a user decision source, or proposed instead"
private const val BASIS = "Include the option definition as basis or quote the self-contained decision"
private const val INVALID = "No confirmed session change. Check action, short fields and visible source refs."

// Accept both structured negative receipts and old errors with a trace. Never forward the
// raw error, arguments or prior note contents. Unknown and interrupted operations stay uncertain.
private fun rejectionHint(text: String?): String {
    if (text == null || !text.startsWith('{')) return INVALID
    val payload = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull()
    val error = (payload?.get("error") as? JsonPrimitive)?.content ?: return INVALID
    return when (val reason = error.substringBefore('\n').removePrefix("[java.lang.IllegalArgumentException] ")) {
        FULL -> "Not changed. $FULL (limit $ACTIVE_LIMIT)."
        MISSING -> "Not changed. $MISSING; search conversation_history for a current ref."
        SOURCE_REQUIRED, DECISION, BASIS -> "Not changed. $reason."
        else -> INVALID
    }
}

internal val UIMessagePart.Tool.isSessionTool get() = toolName == SESSION_STATE || toolName == REQUEST_COMPACTION

/** Keep the protocol pair, not a second copy of a note or handoff instructions. Never echo arbitrary output. */
fun UIMessagePart.sessionReceipt(): UIMessagePart {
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

    fun matches(id: Uuid?) = invocation?.callId == id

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
class SessionStateTool internal constructor(private val research: () -> ContextResearch? = { null }) {
    private class Pending(
        val call: SessionCall,
        val patch: WorkPatch,
        val receipt: List<UIMessagePart>,
    )

    private var pending: Pending? = null
    val awaitingResult get() = pending != null
    fun awaits(id: Uuid?) = pending?.call?.matches(id) == true

    fun definition(
        binding: String,
        verifyArchive: suspend (String, Long?) -> Unit = { _, _ -> throw ToolFailure(MISSING) },
        current: () -> Pair<ContextHistory, Uuid?>,
    ) = Tool(
        name = SESSION_STATE,
        description = """
            临时记忆 / 会话工作笔记: branch only, not files or long-term memory.
            Alongside work, batch finished results (screened searches, wrong files, resolved logs) via
            action="processed" + ref. Cleanup advice only, not progress, deletion or summary. Use activate + ref
            for evidence still needed (e.g. comparisons); release only drops that dependency. No extra step.
            Use when asked to test/view/record. view even when empty. update phase fields (empty clears);
            Non-empty confirmed requires source in the same call. Use source="last_user" only if the latest user message confirms it.
            Save findings, ruled-out causes with evidence, hypotheses and next steps; correct stale notes.
            Prefer alongside independent calls, separately if important. Not every step.
            decide ONLY for explicit user decisions spanning phases of this task: confirmed, scope, source;
            spell out the decision, link basis for shorthand or a new decision quoting a whole follow-up. Never promote temporary requests or reports.
            Replace via decide + target; revoke with later user source or expire when no longer applicable.
            end_phase clears phase notes and refs, not decisions or user agreements. No summary or permission.
            Accepted means staged; check the next committed snapshot. Errors do not confirm a change.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        for (action in sessionActions) add(JsonPrimitive(action))
                    })
                })
                for (key in listOf("goal", "progress", "confirmed", "proposed", "open", "source", "ref", "scope", "basis", "target", "reason")) {
                    put(key, buildJsonObject {
                        put("type", "string")
                        put("description", when (key) {
                            "confirmed" -> "User-confirmed text (max 600 characters); include source unless clearing with an empty string"
                            "source" -> "Required for non-empty confirmed or revoke: last_user, personal message ref or answered ask_user ref"
                            "scope" -> "Task and applicability conditions (decide)"
                            "basis" -> "Earlier message ref defining the choice, required unless quoting a standalone decision"
                            "target" -> "Active decision ID to replace, revoke or expire"
                            "reason" -> "Why revoke or expire"
                            "ref" -> "Comma-separated refs: t:… from history, call:<unique call ID>, path:<unique workspace_read_file path>. 12 active or 12 processed per call."
                            else -> "Update $key (max 600 characters)"
                        })
                    })
                }
            }, required = listOf("action"))
        },
        execute = { input ->
            val (history, replyId) = current()
            val call = SessionCall(history, replyId, SESSION_STATE, binding, input, currentCoroutineContext()[LocalInvocation])
            val patch = beforeToolEffect(INVALID) { history.patch(input.jsonObject, verifyArchive) }
            if (patch == null) {
                // The actual view is supplied once by the next measured request, never duplicated into history.
                listOf(UIMessagePart.Text(if (history.work.prompt() == null) EMPTY else VIEW))
            } else {
                check(pending == null)
                val receipt = listOf(UIMessagePart.Text(ACCEPTED))
                pending = Pending(call, patch, receipt)
                if (patch.processed.isNotEmpty()) research()?.staged(history.committedReply.id, call.index, patch.processed)
                receipt
            }
        },
    )

    /** Confirm only the staged invocation whose own result crossed the write barrier. */
    internal fun committed(message: UIMessage, history: ContextHistory): WorkChange? {
        val before = pending ?: return null
        pending = null
        if (!before.call.confirmed(message, history, before.receipt)) return null
        val count = before.call.index + 1
        return WorkChange(history.ids, count, history.workSources.version(count) ?: return null, before.patch)
    }
}

private suspend fun ContextHistory.patch(
    args: JsonObject,
    verifyArchive: suspend (String, Long?) -> Unit,
): WorkPatch? {
    fun field(name: String): String? {
        val value = args[name] ?: return null
        require(value is JsonPrimitive && value.isString && value.content.length <= 600) { "Expected short text for $name" }
        return value.content.trim()
    }
    fun resolve(value: String?, decision: Boolean = false): HistoryEvidence {
        if (decision && value.isNullOrBlank()) throw ToolFailure(SOURCE_REQUIRED)
        val ref = if (value == "last_user") modelBranch.lastOrNull {
            it.role == MessageRole.USER
        }?.takeIf { it.personalInput }?.bodyRef() else value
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
        if (decision && item.userAnswer.isNullOrBlank() &&
            (part != null && part !is UIMessagePart.Text || !message.personalInput)) throw ToolFailure(DECISION)
        return item
    }
    fun required(name: String) = field(name)?.takeIf { it.isNotEmpty() } ?: throw ToolFailure(INVALID)
    fun target() = required("target").also { if (it !in work.decisions) throw ToolFailure(MISSING) }
    return when (val action = field("action")) {
        "decide" -> {
            require(args.keys.all { it in setOf("action", "confirmed", "source", "scope", "basis", "target") })
            val text = required("confirmed")
            val source = resolve(field("source"), decision = true)
            val site = source.source()
            val row = byId.getValue(site.messageId)
            val basis = field("basis")?.let { resolve(it) }
            // Short answers like “B” are evidence of assent, not the definition of B. Do not
            // silently invent a referent from a later message or from the proposed note itself.
            if (basis != null) {
                val definition = byId.getValue(basis.source().messageId)
                if (position(definition) >= position(row) || basis.name != null || definition.bodyText.isBlank()) {
                    throw ToolFailure(BASIS)
                }
            } else {
                val part = site.partIndex?.let(row.parts::get)
                val answer = source.userAnswer ?: (part as? UIMessagePart.Text)?.text ?: row.bodyText
                val question = (part as? UIMessagePart.Tool)?.inputAsJson() as? JsonObject
                // The answered ask_user reference binds its own question and options, not just “B”.
                val defined = (question?.get("questions") as? JsonArray)?.isNotEmpty() == true
                // A revision has its own target and a supplement its own adoption point.
                // Both can be noted, neither authorizes replacing the user input. A new
                // decision quoting a whole follow-up needs an earlier definition.
                val followUp = "target" !in args && row.originalSite?.supplement != true &&
                    text == answer.trim() && !independentOpening(row)
                if (!defined && (text !in answer || text.count(Char::isLetterOrDigit) < 6 || followUp)) {
                    throw ToolFailure(BASIS)
                }
            }
            WorkPatch(decision = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE,
                if ("target" in args) target() else null, text, required("scope"), source.ref, basis?.ref))
        }
        "revoke", "expire" -> {
            val revoke = action == "revoke"
            require(args.keys.all { it in setOf("action", "target", "reason") || revoke && it == "source" })
            val status = if (revoke) WorkDecision.Status.REVOKED else WorkDecision.Status.EXPIRED
            val id = target()
            val correction = if (!revoke) null else resolve(field("source"), decision = true).also { evidence ->
                // Compare committed coordinates, not timestamps, call ids or the note's text.
                // An answered ask_user can be in a later part of the very same growing row.
                val recorded = work.decisionChanges.getValue(id)
                val site = evidence.source()
                val row = position(byId.getValue(site.messageId))
                if (row < recorded.branch.lastIndex || row == recorded.branch.lastIndex &&
                    (site.partIndex ?: -1) < recorded.throughParts) throw ToolFailure(DECISION)
            }
            WorkPatch(decision = WorkDecision(Uuid.random().toString(), status, id, required("reason"),
                source = correction?.ref))
        }
        "view" -> null
        "update" -> {
            require(args.keys.all { it in setOf("action", "goal", "progress", "confirmed", "source", "proposed", "open") })
            val confirmed = field("confirmed")
            WorkPatch(
                goal = field("goal"), progress = field("progress"), confirmed = confirmed,
                source = if (confirmed.isNullOrEmpty()) null else resolve(field("source"), decision = true).ref,
                proposed = field("proposed"), open = field("open"),
            ).also { require(it != WorkPatch()) { "No state fields" } }
        }
        "processed" -> {
            require(args.keys.all { it == "action" || it == "ref" })
            val refs = required("ref").split(',')
            require(refs.size <= ACTIVE_LIMIT)
            val aliases = refs.map { ref ->
                val item = resolve(ref.trim())
                val site = item.source()
                val index = site.partIndex ?: throw ToolFailure(MISSING)
                val unit = units(site.messageId).getOrNull(index) ?: throw ToolFailure(MISSING)
                val tool = unit.part as? UIMessagePart.Tool ?: throw ToolFailure(MISSING)
                if (unit.withheld || !tool.recoverable || tool.isSessionTool || tool.output.isEmpty() ||
                    tool.stepIndex == null) throw ToolFailure(MISSING)
                // The visible receipt of an archived tool is not the full result. Confirm
                // the same local object the reader would open, without loading its body.
                item.archive?.let { verifyArchive(requireNotNull(it.archiveId), it.totalBytes) }
                item.ref
            }.distinct()
            WorkPatch(processed = aliases)
        }
        "activate", "release" -> {
            val refs = field("ref")?.split(',') ?: throw ToolFailure(MISSING)
            if (refs.size > ACTIVE_LIMIT) throw ToolFailure(FULL)
            val canonical = refs.map { resolve(it.trim()).ref }.distinct()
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
