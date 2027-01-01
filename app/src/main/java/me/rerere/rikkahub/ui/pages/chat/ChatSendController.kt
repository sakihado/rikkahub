package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.service.ConversationAction
import kotlin.uuid.Uuid

internal enum class ChatSubmitMode {
    SEND,
    SEARCH_ONLY,
    APPEND_ONLY,
}

internal enum class ChatSendRejection {
    EMPTY_INPUT,
    INVALID_SEARCH_INPUT,
    MISSING_MODEL,
    ACP_NON_TEXT_UNSUPPORTED,
    ACP_NEEDS_RESET,
}

internal sealed interface ChatSendDecision {
    data object CancelGeneration : ChatSendDecision
    data class EditMessage(val messageId: Uuid, val parts: List<UIMessagePart>) : ChatSendDecision
    data class SendMessage(val parts: List<UIMessagePart>, val answer: Boolean, val searchOnly: Boolean = false) : ChatSendDecision {
        fun action() = ConversationAction.Send(parts, answer, searchOnly = searchOnly)
    }
    data class Rejected(val reason: ChatSendRejection) : ChatSendDecision
}

/**
 * Pure decision controller unifying normal send, long-press append-only (`answer = false`),
 * historical message editing, and active generation cancellation.
 */
internal object ChatSendController {
    fun decide(
        mode: ChatSubmitMode,
        contents: List<UIMessagePart>,
        editingMessageId: Uuid?,
        loading: Boolean,
        chatModel: Model?,
        acp: AcpConfig?,
    ): ChatSendDecision {
        val empty = contents.isEmptyInputMessage()
        if (mode == ChatSubmitMode.SEARCH_ONLY && (empty || editingMessageId != null || acp != null)) {
            return ChatSendDecision.Rejected(ChatSendRejection.INVALID_SEARCH_INPUT)
        }
        if (loading && empty && editingMessageId == null) {
            return ChatSendDecision.CancelGeneration
        }
        if (empty) {
            return ChatSendDecision.Rejected(ChatSendRejection.EMPTY_INPUT)
        }
        if (editingMessageId != null) {
            return ChatSendDecision.EditMessage(
                messageId = editingMessageId,
                parts = contents,
            )
        }
        if (mode == ChatSubmitMode.APPEND_ONLY) {
            return ChatSendDecision.SendMessage(
                parts = contents,
                answer = false,
            )
        }
        if (acp == null && chatModel == null) {
            return ChatSendDecision.Rejected(ChatSendRejection.MISSING_MODEL)
        }
        if (acp != null && contents.any { it !is UIMessagePart.Text }) {
            return ChatSendDecision.Rejected(ChatSendRejection.ACP_NON_TEXT_UNSUPPORTED)
        }
        if (acp?.needsReset == true && !loading) {
            return ChatSendDecision.Rejected(ChatSendRejection.ACP_NEEDS_RESET)
        }
        return ChatSendDecision.SendMessage(
            parts = contents,
            answer = true,
            searchOnly = mode == ChatSubmitMode.SEARCH_ONLY,
        )
    }
}
