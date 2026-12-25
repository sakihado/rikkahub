package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.data.model.MessageNode
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Owned by one conversation page. Never retain messages, renderers, callbacks or view coordinates. */
internal class ChatUiInteractionState {
    private val messages = mutableMapOf<Uuid, Message>()

    fun message(id: Uuid): Message = messages.getOrPut(id) { Message() }

    // Keep unselected branches, but release drafts when their message leaves the conversation.
    fun retain(nodes: List<MessageNode>, previewId: Uuid? = null) {
        val ids = buildSet {
            if (previewId != null) add(previewId)
            for (node in nodes) for (reply in node.messages) {
                add(reply.id)
                // Observe committed steps even when the footer is outside the lazy list viewport.
                if (reply.stopReason == AssistantStopReason.RUNNING || reply.id == previewId) {
                    val state = message(reply.id)
                    state.inlineUsage = reply.inlineUsage(state.inlineUsage)
                }
            }
        }
        messages.keys.retainAll(ids)
    }

    class Message {
        private val groups = mutableMapOf<Int, Toggle>()
        private val notices = mutableMapOf<Int, Toggle>()
        private val tools = mutableMapOf<Pair<Int, String>, Tool>()
        private val thoughts = mutableMapOf<Pair<Int, Instant>, Reasoning>()
        var translationCollapsed by mutableStateOf(false)
        var inlineUsage by mutableStateOf<InlineUsage?>(null)

        fun group(firstPart: Int) = groups.getOrPut(firstPart) { Toggle() }
        fun notice(part: Int) = notices.getOrPut(part) { Toggle() }
        fun tool(partIndex: Int, callId: String) = tools.getOrPut(partIndex to callId) { Tool() }
        fun reasoning(part: Int, created: Instant) = thoughts.getOrPut(part to created) { Reasoning() }
    }

    class Toggle {
        var expanded by mutableStateOf(false)
    }

    class Tool {
        var expanded by mutableStateOf<Boolean?>(null)
        var showResult by mutableStateOf(false)
        val answers by lazy { mutableStateMapOf<String, String>() }
        val multiAnswers by lazy { mutableStateMapOf<String, Set<String>>() }
    }

    class Reasoning {
        var mode by mutableStateOf(ReasoningCardState.Collapsed)
        private var wasLoading = false

        fun update(loading: Boolean, preview: Boolean, autoClose: Boolean) {
            if (loading && preview && mode == ReasoningCardState.Collapsed) mode = ReasoningCardState.Preview
            if (!loading && wasLoading && mode != ReasoningCardState.Collapsed) {
                mode = if (autoClose) ReasoningCardState.Collapsed else ReasoningCardState.Expanded
            }
            wasLoading = loading
        }
    }
}

/** The lazy item may be much taller than the viewport. Require the actual controls to be visible too. */
internal class DebugCardExposure(
    private val itemVisible: () -> Boolean,
    private val report: (String) -> Unit,
) {
    suspend fun reportWhenVisible(callId: String, controlsVisible: () -> Boolean) {
        snapshotFlow { controlsVisible() && itemVisible() }.first { it }
        report(callId)
    }
}
