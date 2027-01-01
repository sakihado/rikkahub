package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** One committed original. Order is the candidate's insertion order, not wall time or protocol IDs. */
@Serializable
sealed interface HistoryOriginal {
    val id: Uuid
    val at: Instant
}

@Serializable
sealed interface InputOrigin {
    @Serializable @SerialName("user") data object User : InputOrigin
    // A revision of a v1 delegated message has provenance but no recorded request ID.
    @Serializable @SerialName("delegated") data class Delegated(val requestId: String?) : InputOrigin
    @Serializable @SerialName("runtime") data object Runtime : InputOrigin

    // The receiver's input ID is the sender's locally assigned call ID. All fields are
    // evidence, never a bearer credential. Edits/forks may quote but cannot issue this work.
    @Serializable @SerialName("assignment")
    data class Assignment(
        val grantId: Uuid, val sender: Uuid, val reply: Uuid, val execution: Uuid,
        val branch: String, val call: Uuid, val receiver: Uuid,
    ) : InputOrigin

    @Serializable @SerialName("report")
    data class Report(
        val assignment: Assignment,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val result: ReportSource? = null,
        // Old reports and their edits had identical provenance. Keep them readable,
        // but never infer a delivery identity from their text or position.
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val receipt: Uuid? = null,
    ) : InputOrigin
}

/** Evidence for the single returned result, not authority to continue the other conversation. */
@Serializable
data class ReportSource(
    val opening: Uuid,
    val reply: Uuid?,
    val execution: Uuid?,
    val response: Uuid?,
    val reason: me.rerere.ai.ui.AssistantStopReason,
)

/** How a runtime opening reached history, not a grant, receipt or user decision. */
@Serializable
enum class NoticeSource { INBOX, COLLABORATION }

/** The opening input has its candidate's ID. Inside an answer this is a supplement or a runtime notice. */
@Serializable
@SerialName("input")
data class HistoryInput(
    val origin: InputOrigin,
    val parts: List<UIMessagePart>,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
    // Old runtime openings have no source. Keep their encoded originals and versions unchanged.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val noticeSource: NoticeSource? = null,
    // Restriction of this opening only. Never a grant to search or to use a saved route.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val searchOnly: Boolean = false,
) : HistoryOriginal {
    /** Origin is provenance, not a receipt. The same material can be edited or forked. */
    fun receiptIn(conversation: Uuid): InputOrigin? = when (val source = origin) {
        is InputOrigin.Assignment -> source.takeIf { it.receiver == conversation && it.call == id }
        is InputOrigin.Report -> source.takeIf { it.assignment.sender == conversation && it.receipt == id }
        else -> null
    }

    init {
        require(parts.isNotEmpty())
        require(!searchOnly || origin == InputOrigin.User)
        require(noticeSource == null || origin == InputOrigin.Runtime)
        require(parts.all { it.isMaterial() && (it is UIMessagePart.Notice) == (origin == InputOrigin.Runtime) })
    }
}

/** The first inclusion of each supplement belongs to the step, not an attempt, response or later execution. */
@Serializable
@SerialName("step")
data class ModelStep(
    val executionId: Uuid,
    val source: ExecutionSource,
    val supplements: List<Uuid> = emptyList(),
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal

@Serializable
sealed interface ResponseBlock {
    /** Includes protocol-native server tools and signature-bearing empty blocks. */
    @Serializable
    @SerialName("content")
    data class Content(val part: UIMessagePart) : ResponseBlock {
        init {
            require(part.isMaterial() && part !is UIMessagePart.Notice)
        }
    }

    /** Provider-produced evidence cannot join the local call table. */
    @Serializable
    @SerialName("external")
    data class External(val part: UIMessagePart.Tool) : ResponseBlock {
        init { require(!part.isLocallyOwned || part.isExecuted) }
    }

    /** No result or executable handle. The locally assigned ID, not protocolId, pairs receipts. */
    @Serializable
    @SerialName("call")
    data class Call(
        val protocolId: String,
        val name: String,
        val arguments: String,
        val requiresDecision: Boolean,
        val metadata: JsonObject? = null,
        val id: Uuid = Uuid.random(),
        val executionScope: String? = null,
        val materialSource: String? = null,
        val delegation: DelegationStamp? = null,
    ) : ResponseBlock
}

@Serializable
@SerialName("response")
data class ModelResponse(
    val stepId: Uuid,
    val blocks: List<ResponseBlock>,
    val usage: TokenUsage? = null,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val protocolId: String? = null,
    val attemptId: Uuid? = null,
    val lastUsage: TokenUsage? = usage,
    val windowKey: String? = null,
    val estimatedInput: Int? = null,
    val newInputMedia: Boolean = false,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
    // Observed in the adopted request, after any recompilation. Absent on pre-H03 samples.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val replayInput: Uuid? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val withoutInput: Boolean = false,
    // The last USER alone cannot attest to other supplements in the same question.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val replayGroup: String? = null,
    // Keep the existing outputLimit wire form. Only the normalized restriction is evidence;
    // never persist a provider's arbitrary finish string. Local display remains independent.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val outputLimit: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val outputRejected: Boolean = false,
) : HistoryOriginal

/** A human decision is already evidence before a tool produces any output. Never an execution grant. */
@Serializable
@SerialName("decision")
data class CallDecision(
    val callId: Uuid,
    val decision: ToolApprovalState,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    init {
        require(decision != ToolApprovalState.Pending && decision != ToolApprovalState.Auto)
    }
}

@Serializable
@SerialName("result")
data class LocalResult(
    val callId: Uuid,
    val outcome: Outcome,
    val output: List<UIMessagePart>,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    enum class Outcome { SUCCESS, FAILED, DENIED }

    init {
        require(output.all { it.isMaterial() && it !is UIMessagePart.Notice })
    }
}

@Suppress("DEPRECATION")
private fun UIMessagePart.isMaterial() = when (this) {
    is UIMessagePart.Tool, is UIMessagePart.ToolCall, is UIMessagePart.ToolResult -> false
    is UIMessagePart.Image -> !url.startsWith("data:")
    else -> true
}

/** A local diagnostic proposal, not a provider-supplied grant. Missing runtime proposal = expired. */
@Serializable
@SerialName("review")
data class LocalReview(
    val callId: Uuid,
    val metadata: JsonObject,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal

/** Delivery receipt after a decision was consumed durably; never overwrite that decision. */
@Serializable
@SerialName("delivery")
data class ReviewReceipt(
    val callId: Uuid,
    val decisionId: Uuid,
    val receipt: String,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal
