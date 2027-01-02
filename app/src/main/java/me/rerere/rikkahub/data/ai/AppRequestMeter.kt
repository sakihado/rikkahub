package me.rerere.rikkahub.data.ai

import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.service.displayUsage
import me.rerere.rikkahub.data.model.Conversation

/**
 * Host-edge assembly binding `:core:runtime`'s [RequestMeter] contract to `:ai`'s concrete
 * protocol replay rules ([replayTarget]) and Android filesystem/image sizing ([AndroidRequestFiles]).
 */
internal val AppRequestMeter: RequestMeter = RequestMeter.create(
    resolveReplay = { provider, params -> provider.replayTarget(params) },
    files = AndroidRequestFiles,
)

internal fun Conversation.displayUsage(settings: Settings, limit: Int?, meter: RequestMeter) =
    displayUsage(me.rerere.rikkahub.service.SettingsCatalog(settings), limit, meter)
