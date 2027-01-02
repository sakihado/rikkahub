package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.replayParams
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.context.historyTokens
import me.rerere.rikkahub.data.ai.context.usageSummary

import me.rerere.ai.agent.expandNotices
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.model.Conversation

/** Local estimate only. Count controls on selected originals, not protocol placeholders. */
internal suspend fun Conversation.historyEstimate(settings: ConversationCatalog, meter: RequestMeter) =
    settings.localTarget(this).let { target ->
        val history = ContextHistory(this, settings.dataAccess(this))
        val attachments = history.attachmentSummary()
        meter.estimateHistoryBytes(ContextProjection(history).render().requestHistory().expandNotices(),
            target?.setting, target.replayParams(bindConfig(settings)))
            .copy(attachmentCount = attachments.count, omittedCount = attachments.omitted)
    }

/** Preserve the actual billing record. Only the fallback estimate is a projection for today's target. */
fun Conversation.displayUsage(settings: ConversationCatalog, limit: Int?, meter: RequestMeter) =
    settings.localTarget(this).let { target ->
        usageSummary(limit, target?.source) {
            ContextProjection(ContextHistory(this, settings.dataAccess(this)))
                .historyTokens(target?.setting, target.replayParams(bindConfig(settings)), meter)
        }
    }
