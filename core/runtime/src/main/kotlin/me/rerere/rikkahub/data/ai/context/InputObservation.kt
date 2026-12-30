package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.effectiveToolCompat
import me.rerere.ai.provider.gatewayActive
import me.rerere.ai.provider.usesResponsesApi
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.MeasurementPayload
import me.rerere.ai.util.RequestFiles
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.utils.JsonInstant

/** Requested cache conditions, not a tariff or proof the gateway honored the request. */
data class CacheConditions(val lifetimeMillis: Long? = null, val blockTokens: Int? = null) {
    init {
        require(lifetimeMillis == null || lifetimeMillis > 0)
        require(blockTokens == null || blockTokens > 0)
    }
}

data class PrefixBlock(val version: String, val starts: MessageRole?, val through: Int)

/** Session-local only. One boundary per message and per part, including a growing assistant reply.
 * Do not retain the request, credentials, tool closures, message bodies or file contents. */
data class InputPrefix(
    val protocol: String,
    val boundaries: List<String>,
    val notes: List<String>,
    val media: List<String> = emptyList(),
    val order: List<PrefixBlock> = emptyList(),
    val schemaTokens: Int = 0,
    val cache: CacheConditions = CacheConditions(),
    val hintTokens: Long = 0,
    // Same configuration but a different compiled leading tool table is a real break.
    val configuration: String? = null,
) {
    /** Structural ceiling, not a prediction of a hit. A changed file has no reliable token offset. */
    fun commonTokens(other: InputPrefix): Int? {
        if (protocol != other.protocol) {
            return if (configuration != null && configuration == other.configuration) 0 else null
        }
        if (media.indices.any { it < other.media.size && media[it] != other.media[it] }) return null
        var common = schemaTokens
        for (index in 0 until minOf(order.size, other.order.size)) {
            if (order[index] != other.order[index]) break
            common = order[index].through
        }
        return common
    }

    // Store only a digest and a count of cached part versions, never bodies or credentials.
    fun digest(count: Int): String = fingerprint("$protocol:$notes:${boundaries.subList(0, count)}")

    fun extends(previous: InputPrefix): Boolean = protocol == previous.protocol && notes == previous.notes &&
        media.take(previous.media.size) == previous.media && boundaries.size >= previous.boundaries.size && previous.boundaries.indices.all {
            boundaries[it] == previous.boundaries[it]
        }
}

internal fun InputPrefix.businessGrowth(previous: InputPrefix, totalDelta: Long): Int? =
    (totalDelta - hintTokens + previous.hintTokens).takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()

/** Capture the local sources actually present on the wire, including nested tool output.
 * Unknown/remote media cannot establish a usage anchor. Do not fetch it to compare projections. */
internal fun MeasurementPayload.mediaSnapshot(files: RequestFiles): MediaSnapshot {
    val local = mutableMapOf<String, String?>()
    val versions = mutableListOf<String>()
    var known = true
    fun visit(parts: List<UIMessagePart>) {
        for (part in parts) {
            val url = when (part) {
                is UIMessagePart.Image -> part.url
                is UIMessagePart.Audio -> part.url
                is UIMessagePart.Video -> part.url
                is UIMessagePart.Document -> part.url
                is UIMessagePart.Tool -> {
                    visit(part.output)
                    continue
                }
                else -> continue
            }
            val revision = when {
                url.startsWith("data:") -> "inline"
                url.startsWith("file:") -> {
                    if (url !in local) local[url] = files.mediaRevision(url)
                    local[url]
                }
                else -> null
            }
            if (revision == null) known = false
            else versions += fingerprint("${part.version()}:$revision")
        }
    }
    messages.forEach { visit(it.parts) }
    return MediaSnapshot(local, versions.takeIf { known })
}

internal data class MediaSnapshot(val local: Map<String, String?>, val versions: List<String>?)

internal fun StepRequest.inputPrefix(
    provider: ProviderSetting,
    payload: MeasurementPayload,
    media: List<String>,
    order: List<PrefixBlock>,
    schemaTokens: Int,
): InputPrefix {
    val visible = payload.messages
    val model = params.model
    val configuration = buildString {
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
    }
    // Keep the full digest (including schema) byte-compatible with existing window keys.
    val protocol = fingerprint(configuration + payload.schema)
    // A compiler note can follow a growing reply. Count its payload, compare it separately,
    // and never infer mobility from user text or skip other synthetic messages (e.g. handoffs).
    val notes = mutableListOf<String>()
    var hintTokens = 0L
    val counted = order.iterator()
    val boundaries = buildList {
        // The counted view retains protocol metadata but skips parser-only file companions
        // and reasoning slots the encoder never emits.
        for (message in visible) {
            val note = if (message.isSynthetic) message.parts.singleOrNull() else null
            if (note != null && note.projectedSource == ProjectedText.PROGRESS_HINT.name) {
                // A compiler-only nudge has no persistent contents to match, but stays in
                // order for commonTokens and in the full token/byte cost for dispatch.
                counted.next()
                hintTokens += listOf(message).messageTokens()
                continue
            }
            if (note != null && note.projectedSource == ProjectedText.MOVING_NOTE.name) {
                notes += "${message.role}:${counted.next().version}"
                continue
            }
            add("${message.role}:${message.id}:${message.ignoreGoogleThoughtSignatures}")
            repeat(message.parts.size) { add(counted.next().version) }
        }
    }
    val ttl = if (provider is ProviderSetting.Claude && provider.promptCaching) when (provider.promptCacheTtl) {
        ClaudePromptCacheTtl.FIVE_MINUTES -> 300_000L
        ClaudePromptCacheTtl.ONE_HOUR -> 3_600_000L
    } else null
    return InputPrefix(protocol, boundaries, notes, media, order, schemaTokens, CacheConditions(ttl), hintTokens,
        fingerprint(configuration))
}

/** Keep the existing display key. A channel match or a transcript key alone says nothing
 * about the system prompt, schema, effective overrides or projected parts of a growing reply. */
fun RequestBudget.bindUsage(window: String): String {
    val input = prefix?.takeIf { it.media.isEmpty() } ?: return window
    val count = input.boundaries.size
    return "$window:$count:${input.digest(count)}:${costs?.total ?: return window}"
}

/** A maintenance rewrite breaks exact-prefix calibration. Within this preparation only, carry a
 * proportional margin for an observed underestimate. Never discount a different projection or
 * carry the entire error of a huge transcript into a small summary. The next report starts fresh. */
fun RequestBudget.forRewriteOf(initial: RequestBudget): RequestBudget {
    if (reportedBase != null || ignoredInput != null || prefix == null ||
        prefix.protocol != initial.prefix?.protocol) return this
    val local = initial.localTokens.toLong()
    val gap = initial.inputTokens - local
    if (local <= 0 || gap <= 0) return this
    val margin = (gap * minOf(local, localTokens.toLong()) + local - 1) / local
    return copy(inputTokens = (inputTokens + margin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
}

/** Hints for the next step, never discounts against a provider or user limit. */
data class InputTrend(
    val growth: Int = 0,
    val error: Int = 0,
    val cacheRead: Int = 0,
    val warm: Boolean = false,
)

/** Classify the selected *single* input, never the turn total. Allow ordinary tokenizer drift.
 * An old underestimate cannot veto a correction near the independent local count. Conversely,
 * a large known media correction need not be justified anew on every subsequent append. */
fun TokenUsage?.inputReport(local: Int, estimate: Int, newMedia: Boolean, bound: Boolean): InputReport {
    if (!bound) return InputReport.UNBOUND
    val input = this?.reportedInput ?: return InputReport.MISSING
    val read = details?.cacheRead ?: cachedTokens
    val write = details?.cacheWrite ?: 0
    val uncached = details?.uncached ?: 0
    if (cachedTokens !in 0..input || read !in 0..input || write !in 0..(input - read) ||
        uncached !in 0..(input - read - write)) {
        return InputReport.INCONSISTENT
    }
    if (input.isExtremeLow(local)) return InputReport.LOW
    val expected = maxOf(local, estimate)
    if (!newMedia && input.toLong() - expected >= maxOf(8192, expected)) return InputReport.AGGREGATE
    return InputReport.SINGLE
}

private fun Int.isExtremeLow(local: Int) = local.toLong() - this >= 8192 && this * 4L <= local

data class InputObservation(
    val prefix: InputPrefix,
    val local: Long,
    val reported: Int,
    val trend: InputTrend,
    val fallback: Int? = null,
)

/** Call only for the chosen request after its provider step is committed. Missing input clears the anchor. */
fun RequestBudget.observation(usage: TokenUsage?): InputObservation? {
    val input = usage?.reportedInput ?: return null
    val key = prefix ?: return null
    val local = costs?.total ?: return null
    // First observation of native media can legitimately dwarf the flat local allowance.
    // On an outlier keep the prior size correction, never the anomalous growth or cache trend.
    if (usage.inputReport(localTokens, inputTokens, newMedia, bound = true) != InputReport.SINGLE) {
        val safe = if (inputTokens.isExtremeLow(localTokens)) localTokens else inputTokens
        return InputObservation(key, local, input, InputTrend(), fallback = safe)
    }
    val read = (usage.details?.cacheRead ?: usage.cachedTokens).takeIf { it in 1..input && it > input - it } ?: 0
    return InputObservation(key, local, input, trend.copy(
        // Only underestimation needs extra headroom. An overestimate must not become fresh pressure.
        error = (input - inputTokens).coerceAtLeast(0), cacheRead = read, warm = read > 0 && trend.cacheRead > 0,
    ))
}

fun RequestBudget.forChat(strict: Int?, previous: InputObservation?): RequestBudget {
    val limits = capacity?.copy(strictInputLimit = strict?.takeIf { it > 0 } ?: capacity.strictInputLimit)
    val limit = limits?.available ?: minOf(inputLimit, strict?.takeIf { it > 0 } ?: Int.MAX_VALUE)
    // Always subtract the uncorrected estimate. The delta already contains all replayed output,
    // including completed tool results, not necessarily the provider's billed completion tokens.
    val base = previous
    if (base == null || prefix == null || costs == null || !prefix.extends(base.prefix)) {
        // Editing text around the very same media is not evidence of a new native upload.
        val unchangedMedia = base != null && prefix != null && prefix.protocol == base.prefix.protocol &&
            prefix.media == base.prefix.media
        return copy(inputLimit = limit, capacity = limits, newMedia = newMedia && !unchangedMedia)
    }
    val delta = costs.total - base.local
    val anchor = base.fallback ?: base.reported
    val next = (anchor + delta).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    // Retain a decaying peak so a tiny acknowledgement after a large result doesn't erase the signal.
    val growth = maxOf(prefix.businessGrowth(base.prefix, delta) ?: 0, base.trend.growth / 2)
    return copy(inputLimit = limit, capacity = limits, inputTokens = next,
        reportedBase = base.reported.takeIf { base.fallback == null },
        ignoredInput = base.reported.takeIf { base.fallback != null },
        newMedia = prefix.media.size > base.prefix.media.size, trend = base.trend.copy(growth = growth))
}
