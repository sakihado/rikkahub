package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.workspace.WorkspaceLayout
import kotlin.uuid.Uuid

/**
 * Environment of a local turn, separate from its model. A Project contributes defaults at creation;
 * folder membership, the last-used preset and subsequent Project edits are NOT execution inputs.
 * Do not serialize this object: the supplementary prompt belongs in the parent's system channel.
 */
internal class LocalTurnScope(settings: Settings, source: Conversation) {
    val assistant = settings.getAssistantOf(source)
    val projectPrompt = source.config?.projectPrompt
    val cwd = source.workspaceCwd
    val hostAccess = source.workspaceHostAccess
    private val conversationId = source.id
    private val presetId = source.assistantId
    private val excluded = source.contextState.excludedMessages

    fun isCurrent(settings: Settings, current: Conversation): Boolean {
        if (current.id != conversationId || current.assistantId != presetId || current.config?.acp != null ||
            current.config?.projectPrompt != projectPrompt || current.workspaceCwd != cwd ||
            current.workspaceHostAccess != hostAccess) return false
        val effective = settings.getAssistantOf(current)
        return effective.id == assistant.id && effective.workspaceId == assistant.workspaceId
    }

    private fun checked(live: () -> Pair<Settings, Conversation>): Conversation {
        val (settings, current) = live()
        check(isCurrent(settings, current)) { "Conversation environment changed; start a new turn." }
        return current
    }

    fun history(live: () -> Pair<Settings, Conversation>, regenerateNodeId: Uuid?, replyId: Uuid?) =
        ContextHistory.recall(checked(live), regenerateNodeId, replyId).let { messages ->
            if (excluded.isEmpty()) messages else messages.filterNot { it.id in excluded }
        }

    /** Resolve only the layout, never connect to SSH, read project files or probe the host. */
    suspend fun handoff(
        live: () -> Pair<Settings, Conversation>,
        regenerateNodeId: Uuid?,
        replyId: () -> Uuid?,
        layout: suspend (Uuid, Boolean) -> WorkspaceLayout?,
    ): JsonObject {
        val workspace = assistant.workspaceId
        val visible = if (workspace != null && cwd != null) {
            checked(live)
            layout(workspace, hostAccess)
        } else null
        // A lookup can suspend. Use the latest committed branch and exclusions *after* it returns.
        return checked(live).conversationHandoff(
            regenerateNodeId, replyId(), workspaceLayout = visible, excludedAtStart = excluded,
        )
    }
}
