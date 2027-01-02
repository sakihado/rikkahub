package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest

/** Excludes history and list fields. Re-evaluate the actual target and grants, not the source preset. */
internal fun Conversation.debugScopeKey(resources: LocalResources) = controlledScopeKey(resources)

/** Shared destination check, not a shared grant. Collaboration separately checks the workspace incarnation. */
internal fun Conversation.controlledScopeKey(resources: LocalResources): String {
    val choices = checkNotNull(config)
    val permissions = listOf(
        dataScopeId.toString(), choices.workspaceId.toString(), choices.skills.sorted().toString(),
        // OCR may send existing attachments before the first main request. Its resolved
        // route (not just the configured model id) is a destination of the same grant.
        resources.target?.requestKey.orEmpty(), resources.child?.requestKey.orEmpty(), resources.ocr?.requestKey.orEmpty(),
        JsonInstant.encodeToString(resources.search), JsonInstant.encodeToString(choices.localTools),
        JsonInstant.encodeToString(resources.servers), choices.web.toString(),
        resources.access.memoryId.orEmpty(), resources.access.historyScope.toString(),
    )
    return debugKey(resources.target?.model, permissions, null)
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
    // Consuming a first-send preference is not an authorization change.
    add(JsonInstant.encodeToString(config?.copy(pendingFirstSend = false)))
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
