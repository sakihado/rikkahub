package me.rerere.rikkahub.data.ai

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import me.rerere.ai.provider.GenerationBinding
import me.rerere.rikkahub.data.db.dao.UsageRecordDAO
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity

private const val TAG = "UsageRecorder"

fun usageStorage(dao: UsageRecordDAO, scope: CoroutineScope) = UsageRecorder { tag, providerSetting, params, usage ->
    if (usage.promptTokens <= 0 && usage.completionTokens <= 0) return@UsageRecorder
    val attemptKey = currentCoroutineContext()[GenerationBinding]?.usageRecordId.takeIf { tag.source == UsageSource.CHAT }
    val record = UsageRecordEntity(
        id = attemptKey ?: 0,
        createdAt = System.currentTimeMillis(),
        source = tag.source.name,
        providerId = providerSetting.id.toString(),
        modelId = params.model.id.toString(),
        modelName = params.model.modelId,
        assistantId = tag.assistantId?.toString(),
        conversationId = tag.conversationId?.toString(),
        promptTokens = usage.promptTokens,
        completionTokens = usage.completionTokens,
        cachedTokens = usage.cachedTokens,
        details = usage.details?.let { me.rerere.rikkahub.utils.JsonInstant.encodeToString(it) },
    )
    // Room 的 suspend 写入自己会切到后台线程
    scope.launch {
        runCatching { dao.insert(record) }
            .onFailure { Log.w(TAG, "Failed to record usage", it) }
    }
}
