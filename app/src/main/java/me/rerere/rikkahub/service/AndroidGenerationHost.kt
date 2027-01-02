package me.rerere.rikkahub.service

import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

import android.content.Context
import android.util.Log
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal class AndroidGenerationHost(private val context: Context, private val events: AppEventBus) : GenerationHost {
    override fun acquire(conversationId: Uuid, executionId: Uuid, activity: SessionActivity): AutoCloseable? {
        if (!ChatGenerationForegroundService.acquire(context, executionId, conversationId, activity)) return null
        return AutoCloseable { ChatGenerationForegroundService.release(context, executionId) }
    }

    override fun preview(id: Uuid, message: UIMessage, sender: String) {
        events.tryEmit(AppEvent.ChatGenerationUpdate(id, message, sender))
    }

    override suspend fun saved(id: Uuid, sender: String, preview: String) {
        events.emit(AppEvent.ChatGenerationEnded(id, sender, preview))
    }

    override fun aborted(id: Uuid, sender: String) {
        events.tryEmit(AppEvent.ChatGenerationEnded(id, sender, null))
    }

    override fun recordFailure(error: Throwable) {
        me.rerere.common.android.Logging.log("ChatService", "runTurn: $error")
        if (error !is OutOfMemoryError) me.rerere.common.android.Logging.log("ChatService", error.stackTraceToString())
    }

    override fun text(key: ChatText) = context.getString(when (key) {
        ChatText.CompressConversation -> R.string.error_title_compress_conversation
        ChatText.Generation -> R.string.error_title_generation
        ChatText.VoiceToolApproval -> R.string.chat_page_voice_tool_approval
        ChatText.ToolApproval -> R.string.error_title_tool_approval
        ChatText.VoiceEmpty -> R.string.chat_page_voice_empty
        ChatText.VoiceResumeQueue -> R.string.chat_page_voice_resume_queue
        ChatText.VoiceToolsBeforeResume -> R.string.chat_page_voice_tools_before_resume
        ChatText.ChatMessageSignatureBlockedGenerating -> R.string.chat_message_signature_blocked_generating
        ChatText.CompressBlockedGenerating -> R.string.chat_page_compress_blocked_generating
        ChatText.ChatTrimHistoryBlockedGenerating -> R.string.chat_trim_history_blocked_generating
        ChatText.ChatCompactAttachmentsNothing -> R.string.chat_compact_attachments_nothing
        ChatText.ChatTrimHistoryNothing -> R.string.chat_trim_history_nothing
        ChatText.Compressing -> R.string.chat_page_compressing
        ChatText.VoiceGenerationFailed -> R.string.chat_page_voice_generation_failed
        ChatText.SendMessage -> R.string.error_title_send_message
        ChatText.RegenerateMessage -> R.string.error_title_regenerate_message
        ChatText.AssistantPageDefaultAssistant -> R.string.assistant_page_default_assistant
        ChatText.ToolsWarning -> R.string.tools_warning
        ChatText.ToolUnavailable -> R.string.error_title_tool_unavailable
    })

    override fun retryStatus(attempt: RetryAttempt): String {
        Log.w("ChatService", "Provider connection failed, retrying in ${attempt.delay} (${attempt.retry}/${attempt.maxRetries})", attempt.cause)
        val reason = when (attempt.cause) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(
            R.string.chat_generation_network_retrying,
            context.getString(reason),
            attempt.retry,
            attempt.maxRetries,
        )
    }
}
