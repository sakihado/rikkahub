package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.history.committedForRecall
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.SessionAgreement
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkDecision
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.restoreAttachment
import kotlin.uuid.Uuid

internal const val AGREEMENT_LIMIT = 1600
internal const val ACTIVE_LIMIT = 12

internal fun List<Uuid>.hasPrefix(prefix: List<Uuid>) = size >= prefix.size && subList(0, prefix.size) == prefix

internal fun ConversationContext.workSources(authorized: List<UIMessage>) = WorkSources(
    authorized, authorized.mapNotNullTo(mutableSetOf()) { if (excludes(it)) it.id else null },
)

/** Hash each preceding message once per snapshot. The growing reply is only bound through its result. */
internal class WorkSources(
    private val branch: List<UIMessage>,
    private val excluded: Set<Uuid>,
    private val legacy: Boolean = false,
) {
    private val prefixes = mutableListOf("")
    private val legacySources by lazy { WorkSources(branch, excluded, legacy = true) }

    // Omission is presentation, not an edit of the evidence. Existing notes made with an
    // omitted file still validate against their original, exact version on load and fork.
    private fun UIMessage.sourceVersion(count: Int = parts.size): String {
        if (legacy || parts.none { it.isAttachmentPart() && it.isOmitted() }) return version(count)
        return copy(parts = parts.map { it.restoreAttachment() }).version(count)
    }

    fun matches(change: WorkChange): Boolean =
        version(change.throughParts, change.branch.size) == change.version ||
            legacySources.version(change.throughParts, change.branch.size) == change.version

    @Synchronized
    fun version(throughParts: Int, length: Int = branch.size): String? {
        val reply = branch.getOrNull(length - 1)?.committedForRecall() ?: return null
        if (reply.id in excluded || throughParts !in 1..reply.parts.size) return null
        while (prefixes.size < length) {
            val message = branch[prefixes.lastIndex]
            val previous = prefixes.last()
            prefixes += if (message.id in excluded) previous else fingerprint("$previous:${message.id}:${message.sourceVersion()}")
        }
        return fingerprint("${prefixes[length - 1]}:${reply.id}:${reply.sourceVersion(throughParts)}")
    }
}

internal data class SessionWork(
    val agreement: SessionAgreement?,
    val task: WorkPatch,
    val active: Set<String>,
    val phaseEnds: List<WorkChange>,
    val anchor: Uuid?,
    val decisionChanges: Map<String, WorkChange>,
    val progressAt: WorkChange?,
    val processed: Map<String, WorkChange>,
) {
    val decisions by lazy { decisionChanges.mapValues { checkNotNull(it.value.patch.decision) } }
    val phaseEnd get() = phaseEnds.lastOrNull()
    // A message ID alone cannot choose between two end_phase receipts in the same reply.
    private val endCounts by lazy { phaseEnds.groupingBy { it.branch.last() }.eachCount() }
    val boundaries get() = endCounts.keys
    val addressablePhases by lazy { endCounts.filterValues { it == 1 }.keys }

    private fun decisionText(entries: Collection<WorkDecision>) = entries.joinToString("\n") { entry ->
        val refs = listOfNotNull(entry.source, entry.basis).joinToString()
        "Task decision ${entry.id} [${entry.scope}] ($refs): ${entry.text}"
    }

    fun agentText(includeTask: Boolean = true, entries: Collection<WorkDecision> = decisions.values) = buildString {
        if (entries.isNotEmpty()) appendLine(decisionText(entries))
        if (!includeTask) return@buildString
        fun field(label: String, value: String?) {
            if (!value.isNullOrBlank()) appendLine("$label: $value")
        }
        field("Goal", task.goal)
        field("Progress", task.progress)
        field("Confirmed (${task.source})", task.confirmed)
        field("Proposed only", task.proposed)
        field("Open", task.open)
        field("Active references", active.joinToString())
    }.trimEnd()

    fun prompt(
        user: Boolean = true,
        agent: Boolean = true,
        entries: Collection<WorkDecision> = if (agent) decisions.values else emptyList(),
    ) = buildString {
        if (user && !agreement?.text.isNullOrBlank()) {
            appendLine("User agreement${if (agreement.locked) " (locked)" else ""}: ${agreement.text}")
        }
        val status = agentText(includeTask = agent, entries = entries)
        if (status.isNotEmpty()) appendLine("Committed session working memory — Agent notes (fallible):\n$status")
    }.trimEnd().takeIf { it.isNotEmpty() }?.let {
        "[Session snapshot, not a new request or permission. New user instructions override old notes.]\n$it"
    }
}

internal fun ContextHistory.resolveWork(): SessionWork {
    val agreement = state.agreements.lastOrNull { nodeIds.hasPrefix(it.branch) }
    var anchor: Uuid? = null
    var task = WorkPatch()
    val decisions = linkedMapOf<String, WorkChange>()
    var progressAt: WorkChange? = null
    val active = linkedSetOf<String>()
    val processed = mutableMapOf<String, WorkChange>()
    val phaseEnds = mutableListOf<WorkChange>()
    for (change in state.work) {
        if (!ids.hasPrefix(change.branch) || change.branch.isEmpty()) continue
        val patch = change.patch
        val decision = patch.decision
        // Branch membership authorizes retirement, never disclosure. Removing a grant
        // cannot undo a committed revision. A missing parent cannot publish a new root.
        val parent = decision?.target
        val attached = parent == null || decisions.remove(parent) != null
        if (!attached || !workSources.matches(change)) {
            noteOrigins?.invalid(change)
            continue
        }
        if (decision != null) {
            noteOrigins?.accepted(change)
            if (decision.status == WorkDecision.Status.ACTIVE) decisions[decision.id] = change
            continue
        }
        noteOrigins?.accepted(change)
        val before = task
        val previousRefs = active.toSet()
        if (patch.endPhase) {
            phaseEnds += change
            progressAt = change
            anchor = change.branch.last()
            task = WorkPatch()
            active.clear()
            processed.clear()
            continue
        }
        task = WorkPatch(
            goal = patch.goal ?: task.goal,
            progress = patch.progress ?: task.progress,
            confirmed = patch.confirmed ?: task.confirmed,
            source = if (patch.confirmed == null) task.source else patch.source,
            proposed = patch.proposed ?: task.proposed,
            open = patch.open ?: task.open,
        )
        // Canonical aliases never contain commas. A multi-ref change has one durable anchor.
        patch.processed.filterNot(active::contains).forEach { processed[it] = change }
        patch.activate?.split(',')?.forEach { ref ->
            processed.remove(ref)
            active.add(ref)
        }
        patch.release?.let { active.removeAll(it.split(',').toSet()) }
        if (before != task || previousRefs != active) anchor = change.branch.last()
        if (before.progress.orEmpty() != task.progress.orEmpty() || before.open.orEmpty() != task.open.orEmpty()) {
            progressAt = change
        }
    }
    return SessionWork(agreement, task, active, phaseEnds, anchor, decisions, progressAt, processed)
}

internal fun ContextHistory.editAgreement(text: String, locked: Boolean, version: String): ConversationContext {
    require(version == branchVersion) { "分支或笔记已变化，请重新打开" }
    require(text.length <= AGREEMENT_LIMIT && (!locked || text.isNotBlank()))
    val old = work.agreement
    require(old?.locked != true || old.text == text) { "请先解锁约定" }
    val note = SessionAgreement(nodeIds, text, locked)
    return state.copy(agreements = state.agreements.filterNot { it.branch == nodeIds } + note)
}

/** Keep no payload, reference, version or authority from a discarded revision. The exact
 * branch prefix still scopes the retirement, so an earlier alternative remains usable. */
private fun WorkChange.retirement(): WorkChange? {
    val revision = patch.decision ?: return null
    val target = revision.target ?: return null
    return copy(version = "", patch = WorkPatch(decision = WorkDecision(
        revision.id, WorkDecision.Status.EXPIRED, target, "",
    )))
}

internal fun List<WorkChange>.excluding(ids: Set<Uuid>) = mapNotNull { change ->
    if (change.branch.any(ids::contains)) change.retirement() else change
}

/** Forked local attachments have new URLs. Validate originals before rebinding even inactive alternatives. */
internal fun ConversationContext.forkWork(
    originals: Map<Uuid, UIMessage>,
    copies: Map<Uuid, UIMessage>,
    access: DataAccess?,
): List<WorkChange> {
    // Compare both URL sets under the same grant. Never bless a formerly visible prefix
    // by hashing the unrestricted copy after validating a restricted source (or vice versa).
    fun UIMessage.authorized() = withoutUncommittedPreview().let { access?.projectTools(it) ?: it }
    return work.mapNotNull { change ->
        val source = change.branch.map { originals[it]?.authorized() ?: return@mapNotNull null }
        val copied = change.branch.map { copies[it]?.authorized() ?: return@mapNotNull null }
        if (!workSources(source).matches(change)) return@mapNotNull change.retirement()
        val version = workSources(copied).version(change.throughParts) ?: return@mapNotNull change.retirement()
        change.copy(version = version)
    }
}
