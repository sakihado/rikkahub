package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.ai.subagent.childTarget
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest

/** Excludes history and list fields. Re-evaluate against the effective assistant, not just its ID. */
internal fun Conversation.debugScopeKey(settings: Settings): String {
    val assistant = settings.getAssistantById(assistantId)
    val choices = checkNotNull(bindConfig(settings).config)
    val permissions = listOf(
        assistant?.id.toString(), dataScopeId.toString(), choices.workspaceId.toString(), choices.skills.sorted().toString(),
        settings.localTarget(this, false)?.routeKey().orEmpty(), settings.childTarget(this)?.routeKey().orEmpty(),
        JsonInstant.encodeToString(assistant?.customHeaders),
        JsonInstant.encodeToString(settings.searchServices.find { choices.web && it.id == choices.searchService }),
        JsonInstant.encodeToString(choices.localTools),
        JsonInstant.encodeToString(settings.mcpServers.filter { it.id in choices.servers }),
        choices.web.toString(), assistant?.enableMemory.toString(), assistant?.useGlobalMemory.toString(),
        assistant?.enableRecentChatsReference.toString(),
    )
    return debugKey(settings.getChatModelOf(this), permissions, null)
}

internal fun Conversation.debugApprovalKey(model: Model?, input: String, scopeKey: String = ""): String =
    debugKey(model, listOf(scopeKey), input)

private fun Conversation.debugKey(model: Model?, permissions: List<String>, input: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: String) {
        val bytes = value.toByteArray()
        digest.update("${bytes.size}:".toByteArray())
        digest.update(bytes)
    }
    add(id.toString())
    add(assistantId.toString())
    add(model?.id.toString())
    add(model?.modelId.orEmpty())
    add(JsonInstant.encodeToString(config))
    add(customSystemPrompt.orEmpty())
    add(workspaceCwd.orEmpty())
    add(workspaceHostAccess.toString())
    permissions.forEach(::add)
    if (input == null) return digest.digest().toHexString()
    add(input)
    add(JsonInstant.encodeToString(contextState))
    for (node in messageNodes) {
        add(node.id.toString())
        add(node.selectIndex.toString())
        for (message in node.messages) {
            add(message.id.toString())
            add(message.role.name)
            add(message.stopReason.toString())
            add(message.version())
        }
    }
    return digest.digest().toHexString()
}

/** An interrupted or persisted tool call cannot acquire a new grant while resuming its old message. */
internal fun UIMessagePart.Tool.isNewDebugCard(index: Int, existingParts: Int): Boolean =
    toolName == DEBUG_ACTION_TOOL_NAME && isPending && !outcomeUnknown && !isInterrupted &&
        index >= existingParts && toolCallId.isNotBlank() && metadata?.containsKey("debug_request_id") != true
