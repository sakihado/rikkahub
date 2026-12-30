package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ReplayTarget
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.ai.util.project
import me.rerere.ai.util.readableResult
import me.rerere.ai.util.replayPayload
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.ai.requestHistory

/** Only the local view transformations used by requestHistory and the target adapter. No
 * attachment preparation, read-back, OCR or generation. Never join by a provider call ID. */
internal class EffectiveTools(private val history: ContextHistory, private val target: ReplayTarget?) {
    class Payload(val presentation: Presentation, val arguments: Boolean, val result: Boolean, val evidence: Boolean = false)

    operator fun get(unit: ContextUnit) = payloads[unit.key]

    private val payloads by lazy {
        val result = mutableMapOf<Pair<Uuid, Int>, Payload>()
        val visible = ContextProjection(history).render()
        val sources = mutableMapOf<Uuid, ArrayDeque<Int>>()
        val remaining = mutableMapOf<Uuid, ArrayDeque<Int>>()
        fun describe(id: Uuid, slot: Int, emitted: UIMessagePart?, reference: Boolean = false) {
            val unit = history.units(id)[slot]
            val input = unit.part
            val evidence = emitted is UIMessagePart.Text
            val payload = when {
                emitted == null -> return
                input is UIMessagePart.ServerTool -> when {
                    reference -> Payload(Presentation.RESULT_REFERENCE, false, false)
                    evidence -> Payload(Presentation.EVIDENCE, false, input.readableResult().isNotEmpty(), true)
                    else -> {
                        val (call, output) = input.replayPayload()
                        Payload(Presentation.ORIGINAL, call.isNotEmpty(), output.isNotEmpty() || input.readableResult().isNotEmpty())
                    }
                }
                input !is UIMessagePart.Tool -> return
                reference && evidence -> Payload(Presentation.SHORT_RECORD, false, false)
                input.isSessionTool || input.isDerivedReceipt && emitted is UIMessagePart.Tool &&
                    (emitted.input != input.input || emitted.output != input.output) ->
                    Payload(Presentation.RECEIPT, false, false, evidence)
                reference -> Payload(Presentation.RESULT_REFERENCE, emitted is UIMessagePart.Tool && emitted.input == input.input, false)
                else -> Payload(when {
                    evidence -> Presentation.EVIDENCE
                    unit.representation == Representation.PREVIEW -> Presentation.PREVIEW
                    else -> Presentation.ORIGINAL
                }, evidence || emitted is UIMessagePart.Tool && emitted.input == input.input,
                    input.output.isNotEmpty() && !(input.retired && input.isInterrupted), evidence)
            }
            result[unit.key] = payload
        }
        for (row in history.modelBranch) {
            if (row.id in history.indexedRows) {
                for (slot in row.parts.indices) result[row.id to slot] = Payload(Presentation.COMPACT_INDEX, false, false)
                continue
            }
            for ((slot, part) in history.renderedTools(row.id)) {
                if (part is UIMessagePart.Text) describe(row.id, slot, part)
                else if (part !is UIMessagePart.Tool || part.isLocallyOwned) {
                    sources.getOrPut(row.id) { ArrayDeque() }.addLast(slot)
                }
            }
        }
        val trimmed = visible.requestHistory { row, index, part ->
            val original = row.parts[index]
            if (original.callId == null) return@requestHistory
            val slot = sources[row.id]?.removeFirstOrNull() ?: return@requestHistory
            describe(row.id, slot, part, original.isHistoryTrimmed() && part !== original)
            if (part.callId != null) remaining.getOrPut(row.id) { ArrayDeque() }.addLast(slot)
        }
        target?.project(trimmed.expandNotices(), null) { row, index, emitted, serverEvidenceHasResult ->
            val slot = remaining[row.id]?.removeFirstOrNull() ?: return@project
            val key = row.id to slot
            val prior = result[key] ?: return@project
            if (emitted == null) result.remove(key)
            else if (emitted is UIMessagePart.Text) {
                result[key] = if (row.parts[index] is UIMessagePart.ServerTool) {
                    Payload(Presentation.EVIDENCE, false, serverEvidenceHasResult, true)
                } else {
                    Payload(if (prior.presentation == Presentation.ORIGINAL) Presentation.EVIDENCE else prior.presentation,
                        prior.arguments, prior.result, true)
                }
            }
        }
        result
    }
}
