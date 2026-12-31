package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.Serializable
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ReplayTarget
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.ai.util.measurementPayload
import me.rerere.rikkahub.data.ai.requestHistory

@Serializable
data class ManualFeedback(val preference: Int, val percent: Int, val samples: Int, val trusted: Int, val hits: Int)

/** The selected tool scope before cleanup, then the actual local rendition (before a potential summary). */
@Serializable
data class ManualTools(
    val mandatory: Int,
    val activated: Int,
    val activatedTokens: Long,
    val working: Int,
    val other: Int,
    val releasable: Long,
    val arguments: Long,
    val results: Long,
    val references: Long,
    val fallback: Int,
)

/** Only idle plans request this projection. Never infer permission from the presence of a marker. */
internal class ManualInspection(
    private val window: ProtectionWindow,
    private val candidate: ContextHistory,
    private val groups: Map<TrimGroup, List<TrimmableStepSize>>,
    private val target: ReplayTarget,
) {
    private val history = window.history
    private val offered by lazy {
        groups.values.asSequence().flatten().mapTo(hashSetOf()) { it.messageId to it.partIndex }
    }

    private fun mustKeep(unit: ContextUnit) = unit.hard || !history.facts.batchSafe(unit) ||
        window.protected(unit.messageId) || unit.part.isDerivedReceipt ||
        window.keepSteps > 0 && unit.batch in window.batches ||
        Protection.PROTOCOL in window.fact(unit).protections

    fun retained(unit: ContextUnit): MaintenanceDecision = when {
        history.facts.fallback(unit) != null -> MaintenanceDecision.FALLBACK
        !history.facts.batchSafe(unit) -> MaintenanceDecision.KEEP
        unit.hard || Protection.PROTOCOL in window.fact(unit).protections -> MaintenanceDecision.PROTOCOL
        unit.key in offered -> MaintenanceDecision.NOT_SELECTED
        window.soft(unit.batch) && window.activated(unit.batch) -> MaintenanceDecision.ACTIVE
        window.soft(unit.batch) && unit.batch in window.batches -> MaintenanceDecision.RECENT_BATCH
        window.soft(unit.batch) -> MaintenanceDecision.ACTIVE
        unit.representation == Representation.REFERENCE && !unit.folded &&
            unit.part is UIMessagePart.Tool && !history.facts.canFold(unit) -> MaintenanceDecision.PROTOCOL
        unit.representation == Representation.REFERENCE -> MaintenanceDecision.ALREADY_REDUCED
        unit.part.isDerivedReceipt -> MaintenanceDecision.KEEP
        else -> MaintenanceDecision.NO_GAIN
    }

    val summary by lazy {
        var mandatory = 0
        var activated = 0
        var tokens = 0L
        var working = 0
        var other = 0
        var fallback = 0
        for (unit in history.units) {
            if (unit.batch == null || unit.covered || unit.withheld || window.manual?.includes(unit) != true) continue
            if (history.facts.fallback(unit) != null) fallback++
            when {
                mustKeep(unit) -> mandatory++
                UseSignal.EXPLICIT in window.fact(unit).signals -> {
                    activated++
                    tokens += unit.tokens
                }
                window.working(unit.batch) -> working++
                else -> other++
            }
        }
        val payload = ContextProjection(candidate).render().requestHistory().expandNotices().measurementPayload(target)
        val costs = payload.messages.inputCosts("")
        ManualTools(mandatory, activated, tokens, working, other, groups.keys.sumOf { it.savedTokens.coerceAtLeast(0) },
            costs.toolInput, costs.toolOutput, costs.references + costs.indexes, fallback)
    }
}
