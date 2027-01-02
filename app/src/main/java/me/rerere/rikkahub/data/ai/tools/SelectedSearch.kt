package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.service.ConversationOptions

internal fun ConversationOptions.searchTools(resources: LocalResources): Set<Tool> =
    if (exposed.search == SearchMode.EXTERNAL && resources.search != null) {
        createSearchTools(checkNotNull(resources.search), resources.searchCommon)
    } else emptySet()
