package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest

/** Excludes history and list fields. Re-evaluate against the effective assistant, not just its ID. */
internal fun Conversation.debugScopeKey(settings: Settings): String {
    val assistant = settings.getAssistantOf(this)
    val permissions = listOf(
        assistant.id.toString(), assistant.workspaceId.toString(), assistant.enabledSkills.sorted().toString(),
        JsonInstant.encodeToString(assistant.localTools),
        JsonInstant.encodeToString(settings.mcpServers.filter { it.id in assistant.mcpServers }.map { server ->
            val access = server.commonOptions
            listOf(server.id.toString(), access.enable.toString()) + access.tools.map {
                "${it.name}:${it.enable}:${it.needsApproval}"
            }
        }),
        assistant.enableWebSearch.toString(), assistant.enableMemory.toString(), assistant.useGlobalMemory.toString(),
        assistant.enableRecentChatsReference.toString(), JsonInstant.encodeToString(assistant.regexes),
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
    add(modeInjectionIds.sorted().joinToString())
    add(lorebookIds.sorted().joinToString())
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

internal fun Assistant.debugInput(text: String): String {
    require(text.isNotBlank() && text.length <= 32 * 1024)
    val prepared = listOf(UIMessagePart.Text(text)).replaceUserRegexes(this).single() as UIMessagePart.Text
    return prepared.text
}

/** An interrupted or persisted tool call cannot acquire a new grant while resuming its old message. */
internal fun UIMessagePart.Tool.isNewDebugCard(existing: Set<String>): Boolean =
    toolName == DEBUG_ACTION_TOOL_NAME && isPending && !outcomeUnknown && !isInterrupted &&
        toolCallId.isNotBlank() && toolCallId !in existing && metadata?.containsKey("debug_request_id") != true
