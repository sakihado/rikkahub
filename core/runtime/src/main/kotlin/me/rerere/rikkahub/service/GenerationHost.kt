package me.rerere.rikkahub.service

import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/** Display and lifetime effects only. The host cannot publish a reply or cancel a session here. */
interface GenerationHost {
    fun acquire(conversationId: Uuid, executionId: Uuid, activity: SessionActivity): AutoCloseable?
    fun preview(id: Uuid, message: UIMessage, sender: String)
    suspend fun saved(id: Uuid, sender: String, preview: String)
    fun aborted(id: Uuid, sender: String)
    fun recordFailure(error: Throwable)
    fun text(key: ChatText): String
    fun retryStatus(attempt: RetryAttempt): String
}

enum class ChatText {
    CompressConversation,
    Generation,
    VoiceToolApproval,
    ToolApproval,
    VoiceEmpty,
    VoiceResumeQueue,
    VoiceToolsBeforeResume,
    ChatMessageSignatureBlockedGenerating,
    CompressBlockedGenerating,
    ChatTrimHistoryBlockedGenerating,
    ChatCompactAttachmentsNothing,
    ChatTrimHistoryNothing,
    Compressing,
    VoiceGenerationFailed,
    SendMessage,
    RegenerateMessage,
    AssistantPageDefaultAssistant,
    ToolsWarning,
    ToolUnavailable,
}
