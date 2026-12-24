package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache

internal val TimelineCacheWindow = LazyLayoutCacheWindow(aheadFraction = 0.75f, behindFraction = 0.75f)

internal fun Settings.timelineConfig(): TimelineProjectionConfig = TimelineProjectionConfig(
    splitAssistantParagraphs = displaySetting.showAssistantBubble && displaySetting.splitAssistantBubbleByParagraph,
    chainOfThoughtStyle = displaySetting.chainOfThoughtStyle,
)

/** One sequential worker per page. Conflate input, not output: restarting on each token can starve
 * the first projection, or race the incremental parser against its previous update. */
@Composable
internal fun rememberTimeline(
    display: ConversationDisplay,
    cache: MarkdownDocumentCache,
    config: TimelineProjectionConfig,
): TimelineProjection? {
    var timeline by remember(cache) { mutableStateOf<TimelineProjection?>(null) }
    val current by rememberUpdatedState(display)
    val options by rememberUpdatedState(config)
    LaunchedEffect(cache) {
        var previous: TimelineProjection? = null
        var streamKey: List<Any?>? = null
        var parser = MarkdownStreamParser()
        var history: ContextHistory? = null
        var lastCommitted: Conversation? = null
        snapshotFlow { current to options }.conflate().collect { (input, settings) ->
            val next = withContext(Dispatchers.Default) {
                val key = input.preview?.let {
                    listOf(it.incarnation, it.turnId, it.nodeId, it.messageId, it.message.parts.lastIndex)
                }
                if (key != streamKey) {
                    parser = MarkdownStreamParser()
                    streamKey = key
                }
                if (input.committed !== lastCommitted) {
                    history = ContextHistory(input.committed)
                    lastCommitted = input.committed
                }
                TimelineProjection.project(input, checkNotNull(history), cache, settings, previous, parser)
            }
            previous = next
            timeline = next
        }
    }
    return timeline
}
