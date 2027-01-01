package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UserOrigin
import me.rerere.ai.util.canTrimClientTool
import me.rerere.ai.util.canTrimServerTool
import me.rerere.rikkahub.data.ai.history.archive
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.TrimmedOutput
import kotlin.uuid.Uuid

internal val TERMINAL_INTERRUPTED_STOPS = setOf(
    AssistantStopReason.ERROR,
    AssistantStopReason.CANCELLED,
    AssistantStopReason.TRUNCATED,
)

/** Partial first-turn plain text retained by [withoutUncommittedPreview] is settled history, not an active buffer. */
internal val UIMessage.isSettledInterruptedText: Boolean
    get() = role == MessageRole.ASSISTANT &&
        stopReason in TERMINAL_INTERRUPTED_STOPS &&
        committedPartCount == 0 &&
        getTools().isEmpty() &&
        parts.none { it.incomplete }

internal val UIMessage.hasUncommittedParts: Boolean
    get() = committedPartCount != null &&
        committedPartCount != parts.size &&
        !isSettledInterruptedText

internal val UIMessage.answerOrInput get() = originalSite?.candidateId ?: id
internal val UIMessage.startsTurn get() = role == MessageRole.USER && originalSite?.questionId == null
/** Only legacy messages need part metadata. Neither a preset nor an unknown original
 * constitutes evidence of a personal decision or a diagnostic request. */
internal val UIMessage.userOrigin: UserOrigin?
    get() = when {
        role != MessageRole.USER -> null
        isNoticeOnly || isSynthetic -> UserOrigin.RUNTIME
        originalSite != null -> originalSite?.origin ?: UserOrigin.AUTHORED
        parts.any { it.metadata?.get("source") == kotlinx.serialization.json.JsonPrimitive("debug_send") } -> UserOrigin.DELEGATED
        else -> UserOrigin.USER
    }

internal val UIMessage.isDebugDelegated get() = userOrigin == UserOrigin.DELEGATED
internal val UIMessage.personalInput get() = userOrigin == UserOrigin.USER

/** A supplement is another input in the same question, not the start of a new turn. */
internal val List<UIMessage>.questionStart get() = indexOfLast { it.startsTurn }.coerceAtLeast(0)
internal val ContextHistory.questionText get() = modelBranch.drop(modelBranch.questionStart)
    .filter { it.role == MessageRole.USER && !it.isNoticeOnly }.joinToString("\n") { it.bodyText }

internal fun UIMessage.bodySource() = ContextSource(id, -1, fingerprint(
    role.name + parts.indices.filter { parts[it] is UIMessagePart.Text }.joinToString(":") { blockVersion(it) },
))

internal val UIMessage.bodyText get() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
internal val UIMessagePart.callId: String? get() = when (this) {
    is UIMessagePart.Tool -> toolCallId
    is UIMessagePart.ServerTool -> toolCallId
    else -> null
}

internal val UIMessagePart.decision get() = this is UIMessagePart.Tool && (toolName == "ask_user" ||
    approvalState is ToolApprovalState.Answered || approvalState is ToolApprovalState.Denied)
// Retirement ends local handling, not uncertainty. Keep the operation protected and
// out of result-based observations without holding the whole reply open forever.
internal val UIMessagePart.retiredCall get() = this is UIMessagePart.Tool && retired
internal val UIMessagePart.incomplete get() = !retiredCall && lacksFinalResult
internal val UIMessagePart.lacksFinalResult get() = when (this) {
    is UIMessagePart.Tool -> retired || !isExecuted || isInterrupted || outcomeUnknown || approvalState == ToolApprovalState.Pending
    is UIMessagePart.ServerTool -> !isFinished
    else -> false
}
internal val UIMessagePart.recoverable get() = when (this) {
    is UIMessagePart.Tool -> canTrimClientTool()
    is UIMessagePart.ServerTool -> canTrimServerTool()
    else -> false
}

internal enum class Representation { ORIGINAL, PREVIEW, SUMMARY, REFERENCE, COVERED }

/** Coordinates never depend on filtered/projected indices, or on the uniqueness of a provider ID. */
internal data class ContextUnit(
    val messageId: Uuid,
    val index: Int,
    val part: UIMessagePart,
    val pinned: Boolean,
    val temporary: Boolean,
    val firstCoverage: Uuid?,
    val representation: Representation,
    val withheld: Boolean = false,
    val intent: TrimmedOutput? = null,
    val folded: Boolean = false,
) {
    val batch: BatchKey? get() = part.callId?.let {
        val step = (part as? UIMessagePart.Tool)?.stepIndex
        BatchKey(messageId, step, if (step == null) index else -1)
    }
    // A request placeholder is not new evidence to trim or summarize into a persistent record.
    val key get() = messageId to index
    val protections: Set<Protection> by lazy {
        buildSet {
            if (withheld) add(Protection.WITHHELD)
            if (pinned) add(Protection.PIN)
            if (temporary) add(Protection.ONCE)
            if (part.decision) add(Protection.DECISION)
            if (part.lacksFinalResult) add(Protection.UNSETTLED)
            if (part.callId != null && !part.recoverable && !part.isDerivedReceipt) add(Protection.IRRECOVERABLE)
        }
    }
    val hard get() = protections.isNotEmpty()
    val covered get() = representation == Representation.COVERED
    // A result-only reference still carries the call. The meter, not this coarse
    // predicate, proves a profitable complete group and checks the selected scope.
    val canTrim get() = !hard && !covered && part.recoverable &&
        (representation != Representation.REFERENCE || part is UIMessagePart.Tool && !folded)
    val tokens get() = estimateParts(listOf(part)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun UIMessagePart.normalRepresentation() = if (this is UIMessagePart.Tool && archive() != null) {
    Representation.PREVIEW
} else Representation.ORIGINAL

@Serializable
data class ToolContextStatus(
    val index: Int,
    val name: String,
    val representation: String,
    val pinned: Boolean,
    val temporary: Boolean,
    val canTrim: Boolean,
    val tokens: Int,
    val ref: String,
    val facts: String,
    // Preserve the REFERENCE wire category while distinguishing what survives in the local projection.
    val rendition: String? = null,
    val fallback: String? = null,
)

@Serializable
data class MessageContextStatus(
    val messageId: Uuid,
    val version: String,
    val body: String,
    val bodyPinned: Boolean,
    val temporary: Boolean,
    val hasBody: Boolean,
    val editable: Boolean,
    val canSummarize: Boolean,
    val tools: List<ToolContextStatus>,
    val handoffId: Uuid?,
    val firstId: Uuid?,
    val coveredCount: Int,
    val total: Int,
    val bodyTokens: Int,
    val summaryTokens: Int?,
    val summary: String?,
    val excluded: Boolean = false,
    val exclusionHandoffs: Int = 0,
    val origin: UserOrigin? = null,
    /** Full-scope candidates include batches which have no profitable single-output change. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val trimCount: Int = tools.count { it.canTrim },
) {
    // Legacy readers still consume this bit; never accept a separate source of truth.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val delegated: Boolean = origin == UserOrigin.DELEGATED || origin == UserOrigin.ASSIGNMENT || origin == UserOrigin.REPORT
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val whole = !excluded && bodyPinned && tools.all { it.pinned }
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val protected = !excluded && (bodyPinned || tools.any { it.pinned })

    val visibilityAction get() = if (excluded) ContextAction.INCLUDE else ContextAction.EXCLUDE
    val canProtect get() = editable && !excluded && (hasBody || tools.isNotEmpty())
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val canRestore = allows(ContextAction.RESTORE) && (coveredCount > 0 || summary != null || body == "REFERENCE")
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val actions = ContextAction.entries.filter { allows(it) }
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val toolActions = tools.associate { tool -> tool.index to ContextAction.entries.filter { allows(it, tool) } }

    fun allows(action: ContextAction, index: Int = -1): Boolean {
        val tool = if (index == -1) null else tools.singleOrNull { it.index == index } ?: return false
        return allows(action, tool)
    }

    private fun allows(action: ContextAction, tool: ToolContextStatus?): Boolean {
        if (action == ContextAction.READ) return tool != null // owner-side read, not model recall
        if (!editable) return false
        if (action == visibilityAction) return tool == null
        if (excluded) return false
        return when (action) {
            ContextAction.PIN_ALL, ContextAction.UNPIN_ALL -> tool == null && canProtect
            ContextAction.PIN_BODY, ContextAction.UNPIN_BODY -> tool == null && hasBody
            ContextAction.RESTORE -> if (tool == null) hasBody else tool.representation == "REFERENCE"
            ContextAction.PIN_TOOL, ContextAction.UNPIN_TOOL -> tool != null
            ContextAction.TRIM -> tool?.canTrim ?: (trimCount > 0)
            ContextAction.NEXT -> if (tool != null) !tool.pinned else hasBody && !bodyPinned
            ContextAction.CANCEL_NEXT -> true
            ContextAction.PREVIEW, ContextAction.SUMMARY -> tool == null && canSummarize
            else -> false
        }
    }
}
