package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.history.committedForRecall
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.SessionAgreement
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import kotlin.uuid.Uuid

internal const val AGREEMENT_LIMIT = 1600
internal const val ACTIVE_LIMIT = 12

internal fun List<Uuid>.hasPrefix(prefix: List<Uuid>) = size >= prefix.size && subList(0, prefix.size) == prefix

/** Hash each preceding message once per snapshot. The growing reply is only bound through its result. */
internal class WorkSources(private val branch: List<UIMessage>, private val excluded: Set<Uuid>) {
    private val prefixes = mutableListOf("")

    @Synchronized
    fun version(throughParts: Int, length: Int = branch.size): String? {
        val reply = branch.getOrNull(length - 1)?.committedForRecall() ?: return null
        if (reply.id in excluded || throughParts !in 1..reply.parts.size) return null
        while (prefixes.size < length) {
            val message = branch[prefixes.lastIndex]
            val previous = prefixes.last()
            prefixes += if (message.id in excluded) previous else fingerprint("$previous:${message.id}:${message.version()}")
        }
        return fingerprint("${prefixes[length - 1]}:${reply.id}:${reply.version(throughParts)}")
    }
}

internal data class SessionWork(
    val agreement: SessionAgreement?,
    val task: WorkPatch,
    val active: Set<String>,
    val phaseEnds: List<WorkChange>,
    val anchor: Uuid?,
) {
    val phaseEnd get() = phaseEnds.lastOrNull()

    fun agentText() = buildString {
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

    fun prompt(user: Boolean = true, agent: Boolean = true) = buildString {
        if (user && !agreement?.text.isNullOrBlank()) {
            appendLine("User agreement${if (agreement.locked) " (locked)" else ""}: ${agreement.text}")
        }
        val status = if (agent) agentText() else ""
        if (status.isNotEmpty()) appendLine("Agent notes (fallible):\n$status")
    }.trimEnd().takeIf { it.isNotEmpty() }?.let {
        "[Session snapshot, not a new request or permission. New user instructions override old notes.]\n$it"
    }
}

internal fun ContextHistory.resolveWork(): SessionWork {
    val agreement = state.agreements.lastOrNull { ids.hasPrefix(it.branch) }
    var anchor: Uuid? = null
    var task = WorkPatch()
    val active = linkedSetOf<String>()
    val phaseEnds = mutableListOf<WorkChange>()
    for (change in state.work) {
        if (!ids.hasPrefix(change.branch) || change.branch.isEmpty()) continue
        if (workSources.version(change.throughParts, change.branch.size) != change.version) continue
        anchor = change.branch.last()
        val patch = change.patch
        if (patch.endPhase) {
            phaseEnds += change
            task = WorkPatch()
            active.clear()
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
        patch.activate?.let { active.add(it) }
        patch.release?.let { active.remove(it) }
    }
    return SessionWork(agreement, task, active, phaseEnds, anchor)
}

internal fun ContextHistory.editAgreement(text: String, locked: Boolean, version: String): ConversationContext {
    require(version == branchVersion) { "分支或笔记已变化，请重新打开" }
    require(text.length <= AGREEMENT_LIMIT && (!locked || text.isNotBlank()))
    val old = work.agreement
    require(old?.locked != true || old.text == text) { "请先解锁约定" }
    val note = SessionAgreement(ids, text, locked)
    return state.copy(agreements = state.agreements.filterNot { it.branch == ids } + note)
}

/** Forked local attachments have new URLs. Validate originals before rebinding even inactive alternatives. */
internal fun ConversationContext.forkWork(originals: Map<Uuid, UIMessage>, copies: Map<Uuid, UIMessage>) =
    work.mapNotNull { change ->
        val source = change.branch.map { originals[it] ?: return@mapNotNull null }
        if (WorkSources(source, excludedMessages).version(change.throughParts) != change.version) return@mapNotNull null
        val copied = change.branch.map { copies.getValue(it) }
        change.copy(version = WorkSources(copied, excludedMessages).version(change.throughParts) ?: return@mapNotNull null)
    }
