package me.rerere.rikkahub.data.ai.context

import java.io.File
import java.net.URI
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.effectiveToolCompat
import me.rerere.ai.provider.executionSource
import me.rerere.ai.provider.gatewayActive
import me.rerere.ai.provider.usesResponsesApi
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.MeasurementPayload
import me.rerere.ai.util.mediaRevision
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant

/** Session-local only. One boundary per message and per part, including a growing assistant reply.
 * Do not retain the request, credentials, tool closures, message bodies or file contents. */
internal data class InputPrefix(val protocol: String, val boundaries: List<String>, val notes: List<String>, val media: List<String> = emptyList()) {
    // Store only a digest and a count of cached part versions, never bodies or credentials.
    fun digest(count: Int): String = fingerprint("$protocol:$notes:${boundaries.subList(0, count)}")

    fun extends(previous: InputPrefix): Boolean = protocol == previous.protocol && notes == previous.notes &&
        media.take(previous.media.size) == previous.media && boundaries.size >= previous.boundaries.size && previous.boundaries.indices.all {
            boundaries[it] == previous.boundaries[it]
        }
}

private fun List<UIMessagePart>.mediaVersions(out: MutableList<String>): Boolean {
    for (part in this) {
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Tool -> {
                if (!part.output.mediaVersions(out)) return false
                continue
            }
            else -> continue
        }
        // Part version includes inline bytes, page, MIME and conversion metadata.
        val revision = when {
            url.startsWith("data:") -> "inline"
            url.startsWith("file:") -> runCatching { File(URI(url)).mediaRevision() }.getOrNull() ?: return false
            else -> return false
        }
        out += fingerprint("${part.version()}:$revision")
    }
    return true
}

internal fun StepRequest.inputPrefix(provider: ProviderSetting, payload: MeasurementPayload): InputPrefix? {
    val visible = payload.messages
    val media = mutableListOf<String>()
    if (!visible.all { it.parts.mediaVersions(media) }) return null
    val model = params.model
    val protocol = fingerprint(buildString {
        appendLine(LocalExecutionTarget(model, provider, false).routeKey())
        appendLine(when (provider) {
            is ProviderSetting.OpenAI -> listOf(
                provider.effectiveClientCompat,
                if (provider.usesResponsesApi()) provider.codexCompatActive else provider.includeHistoryReasoning,
            )
            is ProviderSetting.Google -> listOf(provider.useNativeFileUpload, provider.useInlineFileUpload,
                provider.crossChannelThoughtPolicy, provider.effectiveToolCompat, provider.gatewayActive, provider.effectiveClientCompat)
            is ProviderSetting.Claude -> listOf(provider.promptCaching, provider.promptCacheTtl,
                provider.messagesCompatActive, provider.effectiveClientCompat)
            is ProviderSetting.Account -> Unit
        })
        appendLine(listOf(model.abilities, model.inputModalities, model.outputModalities, params.reasoningLevel))
        appendLine(JsonInstant.encodeToString(params.customHeaders))
        appendLine(payload.generationOptions)
        append(payload.schema)
    })
    // A compiler note can follow a growing reply. Count its payload, compare it separately,
    // and never infer mobility from user text or skip other synthetic messages (e.g. handoffs).
    val notes = mutableListOf<String>()
    val boundaries = buildList {
        // The counted view retains protocol metadata but skips parser-only file companions
        // and reasoning slots the encoder never emits.
        for (message in visible) {
            val note = if (message.isSynthetic) message.parts.singleOrNull() else null
            if (note != null && note.projectedSource == ProjectedText.MOVING_NOTE.name) {
                notes += "${message.role}:${note.version()}"
                continue
            }
            add("${message.role}:${message.id}:${message.ignoreGoogleThoughtSignatures}")
            message.parts.forEach { add(it.version()) }
        }
    }
    return InputPrefix(protocol, boundaries, notes, media)
}

/** Keep the existing display key. A channel match or a transcript key alone says nothing
 * about the system prompt, schema, effective overrides or projected parts of a growing reply. */
internal fun RequestBudget.bindUsage(window: String): String {
    val input = prefix?.takeIf { it.media.isEmpty() } ?: return window
    val count = input.boundaries.size
    return "$window:$count:${input.digest(count)}:${costs?.total ?: return window}"
}

/** A restored size observation is never a cache hit, nor a waiver of a local hard limit.
 * Legacy reports remain available to the UI but cannot certify a replay prefix. */
internal fun PreparedModelRequest.restoreUsage(
    history: ContextHistory,
    chat: Conversation,
    provider: ProviderSetting,
): RequestBudget {
    val prefix = budget.prefix ?: return budget
    if (prefix.media.isNotEmpty() || chat.config?.acp != null) return budget
    val index = history.branch.indexOfLast { it.role == MessageRole.ASSISTANT }
    val reply = history.branch.getOrNull(index) ?: return budget
    val source = reply.lastRequestSource ?: return budget
    if (reply.id in history.state.excludedMessages || reply.isSynthetic || reply.hasUncommittedParts ||
        reply.stopReason in TERMINAL_INTERRUPTED_STOPS ||
        !source.sameTarget(provider.executionSource(step.params.model, step.params.customHeaders))) return budget
    val input = reply.lastUsage?.reportedInput ?: return budget
    val keys = reply.windowKey?.split(':', limit = 4) ?: return budget
    if (keys.size != 4 || keys[0] != history.windowKey(chat, index + 1)) return budget
    val count = keys[1].toIntOrNull()?.takeIf { it in 1..prefix.boundaries.size } ?: return budget
    if (prefix.digest(count) != keys[2]) return budget
    val previous = keys[3].toLongOrNull()?.takeIf { it in 0..budget.localTokens.toLong() } ?: return budget
    // Compare like with like: a large suffix added after this step must not hide an aggregate bill.
    if (input.looksAggregated(reply.estimatedInput ?: previous.toInt())) return budget.copy(ignoredInput = input)
    val next = (input + budget.localTokens.toLong() - previous).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    if (!budget.fits && next < budget.inputTokens) return budget
    return budget.copy(inputTokens = next, reportedBase = input, restored = true)
}

/** A maintenance rewrite breaks exact-prefix calibration. Within this preparation only, carry a
 * proportional margin for an observed underestimate. Never discount a different projection or
 * carry the entire error of a huge transcript into a small summary. The next report starts fresh. */
internal fun RequestBudget.forRewriteOf(initial: RequestBudget): RequestBudget {
    if (initial.reportedBase == null || reportedBase != null || prefix == null ||
        prefix.protocol != initial.prefix?.protocol) return this
    val local = initial.localTokens.toLong()
    val gap = initial.inputTokens - local
    if (local <= 0 || gap <= 0) return this
    val margin = (gap * minOf(local, localTokens.toLong()) + local - 1) / local
    return copy(inputTokens = (inputTokens + margin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
}

/** Hints for the next step, never discounts against a provider or user limit. */
internal data class InputTrend(
    val growth: Int = 0,
    val error: Int = 0,
    val cacheRead: Int = 0,
    val warm: Boolean = false,
)

/** A single HTTP response may bill multiple internal passes. Compare to the estimate for that
 * same request (including tools and any known growth), not to the previous bill. Require both a
 * large absolute discrepancy and a doubling; small framing differences aren't useful evidence. */
internal fun Int.looksAggregated(expected: Int, newMedia: Boolean = false): Boolean =
    !newMedia && toLong() - expected >= maxOf(8192, expected)

internal data class InputObservation(
    val prefix: InputPrefix,
    val local: Long,
    val reported: Int,
    val trend: InputTrend,
    val fallback: Int? = null,
)

/** Call only for the chosen request after its provider step is committed. Missing input clears the anchor. */
internal fun RequestBudget.observation(usage: TokenUsage?): InputObservation? {
    val input = usage?.reportedInput ?: return null
    val key = prefix ?: return null
    val local = costs?.total ?: return null
    // First observation of native media can legitimately dwarf the flat local allowance.
    // On an outlier keep the prior size correction, never the anomalous growth or cache trend.
    if (input.looksAggregated(inputTokens, newMedia)) {
        return InputObservation(key, local, input, InputTrend(), fallback = inputTokens)
    }
    val read = (usage.details?.cacheRead ?: usage.cachedTokens).takeIf { it in 1..input && it > input - it } ?: 0
    return InputObservation(key, local, input, trend.copy(
        // Only underestimation needs extra headroom. An overestimate must not become fresh pressure.
        error = (input - inputTokens).coerceAtLeast(0), cacheRead = read, warm = read > 0 && trend.cacheRead > 0,
    ))
}

internal fun RequestBudget.forChat(strict: Int?, previous: InputObservation?): RequestBudget {
    val limits = capacity?.copy(strictInputLimit = strict?.takeIf { it > 0 } ?: capacity.strictInputLimit)
    val limit = limits?.available ?: minOf(inputLimit, strict?.takeIf { it > 0 } ?: Int.MAX_VALUE)
    // Always subtract the uncorrected estimate. The delta already contains all replayed output,
    // including completed tool results, not necessarily the provider's billed completion tokens.
    val base = previous
    if (base == null || prefix == null || costs == null || !prefix.extends(base.prefix)) {
        return copy(inputLimit = limit, capacity = limits)
    }
    val delta = costs.total - base.local
    val anchor = base.fallback ?: base.reported
    val next = (anchor + delta).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    // Retain a decaying peak so a tiny acknowledgement after a large result doesn't erase the signal.
    val growth = maxOf(next - anchor, base.trend.growth / 2)
    return copy(inputLimit = limit, capacity = limits, inputTokens = next,
        reportedBase = base.reported.takeIf { base.fallback == null },
        ignoredInput = base.reported.takeIf { base.fallback != null },
        newMedia = prefix.media.size > base.prefix.media.size, trend = base.trend.copy(growth = growth))
}
