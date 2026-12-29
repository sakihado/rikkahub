package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.context.ContextHistory
import android.content.Context
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.GenerationBinding
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale

/** 用快速模型生成会话的标题和聊天建议，只负责请求模型，写回会话由调用方处理 */
class ConversationMetaGenerator(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
) {
    /** 快速模型或它的提供商找不到时抛出异常，提示用户检查设置 */
    internal suspend fun generateTitle(request: AuxiliaryRequest, conversation: Conversation): String {
        val target = request.target ?: throw IllegalStateException(context.getString(R.string.error_fast_model_provider_not_found))
        return generate(
            request, target, conversation,
            recentMessages = 4,
            UsageSource.TITLE
        )
            .trim()
    }

    /** 没有配置快速模型时返回 null */
    internal suspend fun generateSuggestions(request: AuxiliaryRequest, conversation: Conversation): List<String>? {
        return generate(
            request, request.target ?: return null, conversation,
            recentMessages = 8,
            UsageSource.SUGGESTION,
        )
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(10)
    }

    private suspend fun generate(
        request: AuxiliaryRequest,
        target: LocalExecutionTarget,
        conversation: Conversation,
        recentMessages: Int,
        source: UsageSource,
    ): String = withContext(GenerationBinding { request.requireCurrent() }) {
        request.requireCurrent()
        val model = target.model
        val providerSetting = target.setting
        val result = usageRecorder.wrap(
            providerManager.getProviderByType(providerSetting),
            UsageTag(source, conversation.assistantId, conversation.id),
        ).generateText(
            providerSetting = providerSetting,
            messages = listOf(
                UIMessage.user(
                    request.prompt.applyPlaceholders(
                        "locale" to Locale.getDefault().displayName,
                        "content" to ContextHistory(conversation).modelBranch
                            .takeLast(recentMessages).joinToString("\n\n") { it.summaryAsText(maxLength = 500) },
                    )
                ),
            ),
            params = backgroundTextGenerationParams(model, conversation.id, request.reasoning),
        )
        result.message.toText()
    }
}
