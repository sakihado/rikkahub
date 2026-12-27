package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal fun interface ConversationReferences {
    fun forEach(visit: (assistantId: String, config: String) -> Unit)

    companion object {
        // A missing dependency must not be mistaken for an empty conversation database.
        val Unavailable = ConversationReferences { throw UnsafeServiceList("无法核对旧会话配置") }
    }
}

private fun JsonElement.entryId(): Uuid? =
    ((this as? JsonObject)?.get("id") as? JsonPrimitive)?.content?.let { Uuid.parseOrNull(it) }

/** Check before normalization or bindConfig can silently select another assistant or provider. */
internal fun IsolatedServices.checkBindings(settings: Settings, references: ConversationReferences) {
    if (assistants.isEmpty() && providers.isEmpty()) return
    val healthy = settings.assistants.mapTo(hashSetOf()) { it.id }
    if (assistants.isNotEmpty()) {
        if (settings.assistantId !in healthy) throw UnsafeServiceList("无法确认选中的助手（损坏 ${assistants.size} 项）")
        if (healthy.size != settings.assistants.size || assistants.values.any { it.entryId() in healthy }) {
            throw UnsafeServiceList("助手配置标识冲突")
        }
    }
    val models = if (providers.isEmpty()) emptySet() else checkProviders(settings)
    references.forEach { assistantId, config ->
        val record = if (config.isEmpty()) null else try {
            JsonInstant.decodeFromString<ConversationConfig>(config)
        } catch (_: IllegalArgumentException) {
            null
        }
        // A source ID on a complete role is provenance, not a foreign key. A partial or
        // damaged row cannot prove independence. Keep the selected/duplicate checks above.
        val independent = record?.role != null && record.defaults != null && record.bindingProblem == null
        if (assistants.isNotEmpty() && !independent && Uuid.parseOrNull(assistantId) !in healthy) {
            throw UnsafeServiceList("无法确认旧会话的助手（损坏 ${assistants.size} 项）")
        }
        if (providers.isNotEmpty() && config.isNotEmpty()) {
            val pinned = (record ?: throw UnsafeServiceList("无法核对旧会话的模型配置")).modelId
            if (pinned != null && pinned !in models) {
                throw UnsafeServiceList("无法确认旧会话的模型（服务商损坏 ${providers.size} 项）")
            }
        }
    }
}

private fun IsolatedServices.checkProviders(settings: Settings): Set<Uuid> {
    val ids = settings.providers.mapTo(hashSetOf()) { it.id }
    val models = hashSetOf<Uuid>()
    for (provider in settings.providers) {
        if (provider.models.any { !models.add(it.id) }) throw UnsafeServiceList("模型标识冲突")
    }
    if (ids.size != settings.providers.size) throw UnsafeServiceList("服务商标识冲突")
    val protectedModels = models.toMutableSet()
    for (provider in DEFAULT_PROVIDERS) {
        if (ids.add(provider.id) && provider.models.any { !protectedModels.add(it.id) }) {
            throw UnsafeServiceList("内置模型标识冲突")
        }
    }
    // Unconfigured global slots contain random UUIDs. Reject actual lost IDs, not every absent slot.
    val selected = listOfNotNull(
        settings.chatModelId, settings.fastModelId, settings.memoryModelId,
        settings.translateModeId, settings.ocrModelId, settings.imageGenerationModelId,
    ).toSet() + settings.assistants.mapNotNull { it.chatModelId }
    for (item in providers.values) {
        val id = item.entryId() ?: throw UnsafeServiceList("无法确认损坏服务商的标识")
        if (!ids.add(id)) throw UnsafeServiceList("服务商标识冲突或内置服务商损坏")
        val entries = (item as JsonObject)["models"] ?: continue
        if (entries !is JsonArray) throw UnsafeServiceList("无法确认损坏服务商的模型列表")
        for (model in entries) {
            val modelId = model.entryId() ?: throw UnsafeServiceList("无法确认损坏服务商的模型标识")
            if (!protectedModels.add(modelId)) throw UnsafeServiceList("模型标识冲突")
            if (modelId in selected) throw UnsafeServiceList("选用的模型所属服务商损坏")
        }
    }
    return models
}
