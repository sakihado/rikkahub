package me.rerere.rikkahub.data.ai.context

import java.security.MessageDigest
import java.util.WeakHashMap
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.canTrimClientTool
import me.rerere.ai.util.canTrimServerTool
import me.rerere.rikkahub.data.ai.history.archive
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal interface DiagnosticErrorCode {
    val errorCode: String
}

internal class ContextStateException(
    override val errorCode: String,
    message: String,
) : IllegalStateException(message), DiagnosticErrorCode {
    val budgetExceeded get() = errorCode == "INPUT_WINDOW_EXCEEDED" || errorCode == "REQUEST_BODY_TOO_LARGE"
}

internal class ContextArgumentException(
    override val errorCode: String,
    message: String,
) : IllegalArgumentException(message), DiagnosticErrorCode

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

// Immutable canonical parts are shared across streaming snapshots. Do not serialize the history per token.
private val versions = WeakHashMap<UIMessagePart, String>()

internal fun fingerprint(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun UIMessagePart.version(): String {
    synchronized(versions) { versions[this]?.let { return it } }
    val version = fingerprint(JsonInstant.encodeToString<UIMessagePart>(this))
    synchronized(versions) { versions[this] = version }
    return version
}

internal fun UIMessage.version(count: Int = parts.size): String = fingerprint(
    role.name + parts.take(count).joinToString(":") { it.version() },
)

internal fun UIMessage.bodySource() = ContextSource(id, -1, fingerprint(
    role.name + parts.filterIsInstance<UIMessagePart.Text>().joinToString(":") { it.version() },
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

internal data class BatchKey(val messageId: Uuid, val step: Int?, val fallback: Int)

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
) {
    val batch: BatchKey? get() = part.callId?.let {
        val step = (part as? UIMessagePart.Tool)?.stepIndex
        BatchKey(messageId, step, if (step == null) index else -1)
    }
    val hard get() = pinned || temporary || part.decision || part.lacksFinalResult ||
        (part.callId != null && !part.recoverable)
    val covered get() = representation == Representation.COVERED
    val canTrim get() = !hard && !covered && representation != Representation.REFERENCE && part.recoverable &&
        !(part is UIMessagePart.Tool && part.isSessionTool)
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
) {
    val whole get() = !excluded && bodyPinned && tools.all { it.pinned }
    val protected get() = !excluded && (bodyPinned || tools.any { it.pinned })
}
