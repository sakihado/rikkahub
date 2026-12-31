package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/** Independent of assistant defaults and provider context windows. K means 1000 tokens. */
@Serializable
data class ConversationContextPolicy(
    val enabled: Boolean = true,
    // Keep the legacy wire name. Zero follows the workload; positive values are soft preferences.
    val triggerTokens: Int = 0,
    // Missing in old records means eight, not the adaptive selection used by new chats.
    val keepRecentAgentSteps: Int = 8,
    // Independent of the soft trigger, even with automatic maintenance disabled.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val strictInputTokens: Int? = null,
    // The old enabled switch included automatic handoffs. Keep that grant independent
    // so an old caller toggling enabled can never turn local-only into paid access.
    val allowHandoff: Boolean = true,
    val targetPercent: Int = 75,
    val expansionPercent: Int = 0,
) {
    init {
        require(targetPercent in targets && expansionPercent in expansions) { "Unsupported context preference" }
    }

    val canHandoff get() = enabled && allowHandoff

    companion object {
        val targets = listOf(60, 70, 75, 80, 90, 95)
        val expansions = listOf(0, 10, 25, 50, 66)
    }
}

/** When two independent operations chose different levels, undoing just the
 * stronger one must reveal the owner's earlier result reference, not the original. */
@Serializable
data class ResultChoice(val manual: Boolean, val owner: Uuid?)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class TrimmedOutput(
    val messageId: Uuid,
    val toolCallId: String,
    val partIndex: Int,
    val bytes: Long,
    val version: String? = null,
    val manual: Boolean = false,
    val owner: Uuid? = null,
    val foldCall: Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val resultChoice: ResultChoice? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val indexed: Boolean = false,
) {
    fun undoFold(): TrimmedOutput? = resultChoice?.let {
        copy(manual = it.manual, owner = it.owner, foldCall = false, resultChoice = null, indexed = false)
    }
}

/** Legacy rolling handoffs depend on a parent. Independent stages depend only on their evidence. */
@Serializable
data class ContextCheckpoint(
    val id: Uuid = Uuid.random(),
    val parentId: Uuid?,
    val covered: List<CoveredMessage>,
    val handoff: String,
    val batch: CompletedBatch? = null,
    // Null only for legacy ranges. Progress (covered/batch) is not the replacement set.
    val replaced: List<CoveredSlice>? = null,
    val automatic: Boolean? = null,
    val createdAt: Long? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val durationMs: Long? = null,
    // Absent on rolling handoffs. May include read-only context that was never replaced.
    val evidence: List<StageEvidence>? = null,
    // Only independent automatic stages can stop replacing their sources without deleting the card.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expanded: Boolean = false,
) {
    val reversible get() = automatic == true && evidence != null
    val applied get() = !reversible || !expanded
    val anchorId: Uuid get() = batch?.replyId ?: replaced?.lastOrNull()?.messageId ?: covered.last().id
}

/** End of a committed tool batch within an append-only assistant message. */
@Serializable
data class CompletedBatch(
    val userId: Uuid,
    val replyId: Uuid,
    val throughParts: Int,
    val lastCallId: String,
    val version: String? = null,
    val userVersion: String? = null,
)

@Serializable
data class CoveredMessage(val id: Uuid, val partCount: Int, val version: String? = null)

@Serializable
data class CoveredSlice(val messageId: Uuid, val parts: List<Int>)

/** Canonical part coordinates, independent of the surrounding messages and of any growing reply tail. */
@Serializable
data class StageEvidence(
    val messageId: Uuid,
    val parts: List<Int>,
    val version: String,
    val summaryVersion: String? = null,
)

/** -1 addresses the visible body. Non-negative indices always refer to canonical parts. */
@Serializable
data class ContextSource(val messageId: Uuid, val index: Int, val version: String)

@Serializable
data class OmittedBlock(val source: ContextSource, val bytes: Long)

@Serializable
data class RetainOnce(val source: ContextSource, val branch: List<Uuid>, val replyId: Uuid? = null)

/** A presentation choice, not another copy of a decision or its text. */
@Serializable
data class DecisionReference(val source: ContextSource, val anchor: Uuid, val version: String)

@Serializable
data class BodySummary(
    val source: ContextSource,
    val text: String,
    val id: Uuid = Uuid.random(),
    val after: Uuid? = null,
)

/** Counts only; never store provider errors, file names, message bodies or arguments here. */
@Serializable
data class MaintenanceRecord(
    val time: Long,
    val reason: String,
    val result: String,
    val before: Int,
    val after: Int,
    val target: Int,
    val recentTokens: Int,
    val protectedCount: Int,
    val batches: Int,
    val trimmed: Int,
    val elapsedMs: Long,
    val afterTrim: Int = before,
    val candidateGroups: Int = 0,
    val softRelaxed: Boolean = false,
    @kotlinx.serialization.Transient val attemptedSource: String? = null,
    val estimatedNetTokens: Long? = null,
    val attachments: Int = 0,
    val shortfall: Long? = null,
    // Before/after remain comparable local projections. These are the actual decision inputs.
    val decisionInput: Int? = null,
    val reportedBase: Int? = null,
    val inputBasis: String? = null,
    val summaryCalls: Int? = null,
    val manualIntent: String? = null,
    val indexed: Int? = null,
    val folded: Int? = null,
)

/** The transcript never contains maintenance events or disposable request previews. */
@Serializable
data class ConversationContext(
    val policy: ConversationContextPolicy = ConversationContextPolicy(),
    val checkpoints: List<ContextCheckpoint> = emptyList(),
    val trimmed: Set<TrimmedOutput> = emptySet(),
    val pins: Set<ContextSource> = emptySet(),
    val retain: Set<RetainOnce> = emptySet(),
    val summaries: List<BodySummary> = emptyList(),
    /** Message IDs retained for the UI but omitted from every model-facing history projection. */
    val excludedMessages: Set<Uuid> = emptySet(),
    // v2 attachment presentation is independent of the immutable input or response.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val omitted: Set<OmittedBlock> = emptySet(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val ignoreSignatures: Set<Uuid> = emptySet(),
    val records: List<MaintenanceRecord> = emptyList(),
    val lastUnproductiveSource: String? = null,
    val agreements: List<SessionAgreement> = emptyList(),
    val work: List<WorkChange> = emptyList(),
    // Only a live regeneration may own a reply before the transcript tail. This is a cursor
    // into the selected branch, never an approval, an execution snapshot or a second history.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val regeneratingReplyId: Uuid? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val decisionReferences: Set<DecisionReference> = emptySet(),
) {
    /** Candidate exclusions cover all its rows. Supplements also depend on the opening question. */
    fun excludes(message: UIMessage): Boolean {
        val site = message.originalSite
        return message.id in excludedMessages || site != null && (site.candidateId in excludedMessages ||
            site.supplement && site.questionId in excludedMessages)
    }

    /** Keep the original list for UI, persistence and cursor validation. Filter before model-side slicing. */
    fun modelHistory(messages: List<UIMessage>): List<UIMessage> =
        if (excludedMessages.isEmpty()) messages else messages.filterNot(::excludes)

    // Editing a parent invalidates all summaries derived from it, not unrelated branches.
    fun revise(id: Uuid, text: String?): ConversationContext {
        require(text == null || text.isNotBlank())
        val invalid = mutableSetOf(id)
        val retained = checkpoints.mapNotNull { checkpoint ->
            when {
                checkpoint.id == id -> text?.let { checkpoint.copy(handoff = it, automatic = false, expanded = false) }
                checkpoint.parentId in invalid -> {
                    invalid += checkpoint.id
                    null
                }
                else -> checkpoint
            }
        }
        return copy(checkpoints = retained)
    }

    /** Legacy callers have no part index; an ambiguous ID must never restore a sibling. */
    fun restore(messageId: Uuid, toolCallId: String): ConversationContext {
        val target = trimmed.singleOrNull { it.messageId == messageId && it.toolCallId == toolCallId } ?: return this
        return copy(trimmed = trimmed - target)
    }

    fun descendants(id: Uuid): Set<Uuid> {
        val affected = mutableSetOf(id)
        for (checkpoint in checkpoints) if (checkpoint.parentId in affected) affected += checkpoint.id
        return affected - id
    }
}
