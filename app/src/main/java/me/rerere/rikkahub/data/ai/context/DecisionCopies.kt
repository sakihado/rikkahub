package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.model.DecisionReference
import kotlin.uuid.Uuid

/** Only a verbatim personal opening, separately present in a surviving, closed-phase decision.
 * Never certify a paraphrase, assent with an external definition, a supplement or part of a row.
 * Recomputed from visible originals and resolved work, never from the previous rendered view. */
internal fun ContextHistory.decisionCopies(): Map<Uuid, DecisionReference> {
    if (work.decisionChanges.isEmpty() || work.phaseEnd == null) return emptyMap()
    val decisions = work.decisionChanges.values.groupBy { it.patch.decision?.source }
    val end = checkNotNull(work.phaseEnd)
    return buildMap {
        for (row in modelBranch.take(facts.current)) {
            if (!row.startsTurn || !row.personalInput || row.originalSite?.imported == true) continue
            val text = row.parts.singleOrNull() as? UIMessagePart.Text ?: continue
            if (!text.metadata.isNullOrEmpty() || text.text.length !in 96..600 || summary(row) != null) continue
            val ref = row.bodyRef()
            if (ref in work.active || row.hasUncommittedParts) continue
            val change = decisions[ref]?.singleOrNull() ?: continue
            val decision = checkNotNull(change.patch.decision)
            if (decision.basis != null || decision.text != text.text || decision.scope.isNullOrBlank()) continue
            val anchor = change.branch.last()
            if (excluded(anchor) || change.branch.lastIndex !in (position(row) + 1)..end.branch.lastIndex ||
                change.branch.size == end.branch.size && change.throughParts > end.throughParts) continue
            val version = fingerprint("${change.version}:${decision.id}:${decision.scope}")
            put(row.id, DecisionReference(row.bodySource(), anchor, version))
        }
    }
}

internal fun UIMessage.decisionPointer(): UIMessage {
    val text = "[User decision ${bodyRef()}: exact user wording in task decisions below.]"
    val site = originalSite?.copy(inputView = fingerprint(text))
    return copy(originalSite = site).projectParts(listOf(UIMessagePart.Text(text).verbatim())) { null }
}

internal fun ContextHistory.reuseDecisions(window: ProtectionWindow): ContextHistory {
    val choices = decisionCopies.filter { (id, _) ->
        val unit = units(id).single()
        unit.representation == Representation.ORIGINAL && !unit.hard && id !in window.recent &&
            window.allows(unit) && !window.protectsActive(unit)
    }
    if (choices.isEmpty()) return this
    val retained = state.decisionReferences.filterNot { it.source.messageId in choices }
    return copy(state = state.copy(decisionReferences = (retained + choices.values).toSet()))
}

internal fun ContextHistory.reportDecisions(research: ContextResearch?, before: ContextHistory? = null) {
    if (research == null) return
    for (entry in state.decisionReferences) {
        val id = entry.source.messageId
        if (excluded(id) || before != null && entry in before.state.decisionReferences) continue
        research.record {
            ResearchEvent.DecisionCopy(id, Uuid.parseHex(entry.source.version), entry.anchor, Uuid.parseHex(entry.version),
                usedDecisions[id] == entry && units(id).single().representation == Representation.REFERENCE)
        }
    }
}
