package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest

/** Only computed for an explicit proposal and its dispatch, never for query snapshots. */
internal fun Conversation.debugApprovalKey(model: Model?, input: String): String {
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
    add(input)
    for (node in messageNodes) {
        val message = node.currentMessage
        add(node.id.toString())
        add(message.id.toString())
        add(message.role.name)
        add(JsonInstant.encodeToString(message.parts))
    }
    return digest.digest().toHexString()
}

internal fun Assistant.debugInput(text: String): String {
    require(text.isNotBlank() && text.length <= 32 * 1024)
    val prepared = listOf(UIMessagePart.Text(text)).replaceUserRegexes(this).single() as UIMessagePart.Text
    return prepared.text
}
