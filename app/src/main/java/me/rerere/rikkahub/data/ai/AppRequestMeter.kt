package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.expandNotices
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.context.historyTokens
import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig

/**
 * Host-edge assembly binding `:core:runtime`'s [RequestMeter] contract to `:ai`'s concrete
 * protocol replay rules ([replayTarget]) and Android filesystem/image sizing ([AndroidRequestFiles]).
 */
internal val AppRequestMeter: RequestMeter = RequestMeter.create(
    resolveReplay = { provider, params -> provider.replayTarget(params) },
    files = AndroidRequestFiles,
)

internal fun LocalExecutionTarget?.replayParams(chat: Conversation) = this?.let {
    LocalTurnBinding(chat, it, DataAccess()).params()
}

/** Preserve the actual billing record. Only the fallback estimate is a projection for today's target. */
internal fun Conversation.displayUsage(settings: Settings, limit: Int?, meter: RequestMeter) =
    settings.localTarget(this).let { target ->
        usageSummary(limit, target?.source) {
            ContextProjection(ContextHistory(this, settings.dataAccess(this)))
                .historyTokens(target?.setting, target.replayParams(bindConfig(settings)), meter)
        }
    }

/** Local estimate only. Count controls on selected originals, not protocol placeholders. */
internal suspend fun Conversation.historyEstimate(settings: Settings, meter: RequestMeter) =
    settings.localTarget(this).let { target ->
        val history = ContextHistory(this, settings.dataAccess(this))
        val attachments = history.attachmentSummary()
        meter.estimateHistoryBytes(ContextProjection(history).render().requestHistory().expandNotices(),
            target?.setting, target.replayParams(bindConfig(settings)))
            .copy(attachmentCount = attachments.count, omittedCount = attachments.omitted)
    }
