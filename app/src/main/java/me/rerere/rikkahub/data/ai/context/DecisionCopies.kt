package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.model.DecisionReference
import kotlin.uuid.Uuid

/** The first original, never the first *visible* row. A later quote can be an assent to
 * earlier definitions, even if the defining material is now summarized or excluded. */
internal fun ContextHistory.independentOpening(row: UIMessage) = branch.firstOrNull()?.id == row.id &&
    row.startsTurn && row.personalInput && row.originalSite?.imported != true

internal fun ContextHistory.decisionCopies(): Map<Uuid, DecisionReference> {
    val end = work.phaseEnd ?: return emptyMap()
    val row = branch.firstOrNull() ?: return emptyMap()
    if (!independentOpening(row) || excluded(row.id) || facts.current == 0) return emptyMap()
    val text = row.parts.singleOrNull() as? UIMessagePart.Text ?: return emptyMap()
    if (!text.metadata.isNullOrEmpty() || text.text.length !in 96..600 || summary(row) != null) return emptyMap()
    val ref = row.bodyRef()
    if (ref in work.active || row.hasUncommittedParts) return emptyMap()
    val change = work.decisionChanges.values.singleOrNull { it.patch.decision?.source == ref } ?: return emptyMap()
    val decision = checkNotNull(change.patch.decision)
    if (decision.target != null || decision.basis != null || decision.text != text.text || decision.scope.isNullOrBlank()) return emptyMap()
    val anchor = change.branch.last()
    if (excluded(anchor) || change.branch.lastIndex !in 1..end.branch.lastIndex ||
        change.branch.size == end.branch.size && change.throughParts > end.throughParts) return emptyMap()
    val version = fingerprint("${change.version}:${decision.id}:${decision.scope}")
    return mapOf(row.id to DecisionReference(row.bodySource(), anchor, version))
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
