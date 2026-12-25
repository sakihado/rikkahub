package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.utils.JsonInstant
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.workspace.WorkspaceLayout
import kotlin.uuid.Uuid

/**
 * Environment of a local turn, separate from its model. A Project contributes defaults at creation;
 * folder membership, the last-used preset and subsequent Project edits are NOT execution inputs.
 * Do not serialize this object: the supplementary prompt belongs in the parent's system channel.
 */
internal class LocalTurnScope(settings: Settings, source: Conversation) {
    val assistant = checkNotNull(settings.getAssistantById(source.assistantId)) { "预设已删除，请重新选择预设" }
    val choices = checkNotNull(source.bindConfig(settings).config)
    private val dataScope = source.dataScopeId
    val memoryId = assistant.memoryId.takeIf { dataScope == assistant.id && assistant.enableMemory }
    val historyScope = dataScope?.takeIf { it == assistant.id && assistant.enableRecentChatsReference }
    private val servers = settings.mcpServers.filter { it.id in choices.servers }
    private val search = settings.searchServices.find { it.id == choices.searchService }?.takeIf { choices.web }
    private val provider = settings.providers.firstOrNull { p -> p.models.any { it.id == choices.modelId } }
    val projectPrompt = source.config?.projectPrompt
    val cwd = source.workspaceCwd
    val hostAccess = source.workspaceHostAccess && !me.rerere.rikkahub.BuildConfig.IS_PLAY_STORE
    private val conversationId = source.id
    private val presetId = source.assistantId
    private val excluded = source.contextState.excludedMessages

    fun isCurrent(settings: Settings, current: Conversation): Boolean {
        if (current.id != conversationId || current.assistantId != presetId || current.config?.acp != null ||
            current.config?.projectPrompt != projectPrompt || current.workspaceCwd != cwd ||
            current.workspaceHostAccess != choices.workspaceHostAccess) return false
        val role = settings.getAssistantById(presetId) ?: return false
        val effective = checkNotNull(current.bindConfig(settings).config)
        if (memoryId != null && (!role.enableMemory || role.memoryId != memoryId)) return false
        if (historyScope != null && !role.enableRecentChatsReference) return false
        if (current.dataScopeId != dataScope || effective.workspaceId != choices.workspaceId ||
            effective.androidShell != choices.androidShell) return false
        return provider == null || provider in settings.providers
    }

    fun toolsCurrent(settings: Settings, current: Conversation): Boolean {
        if (!isCurrent(settings, current)) return false
        val active = checkNotNull(current.bindConfig(settings).config)
        return active.localTools.containsAll(choices.localTools) && active.skills.containsAll(choices.skills) &&
            active.servers.containsAll(choices.servers) && servers == settings.mcpServers.filter { it.id in choices.servers } &&
            (search == null || active.web && search == settings.searchServices.find { it.id == active.searchService })
    }

    // A restored approval must refer to the same role, workspace, endpoint, tools and data access.
    // Never persist settings or credentials in a message.
    fun toolBinding(workspace: String?): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val inputs = listOf(
            conversationId.toString(), presetId.toString(), memoryId, historyScope?.toString(), workspace, cwd,
            choices.workspaceId?.toString(), hostAccess.toString(), choices.modelId?.toString(),
            JsonInstant.encodeToString(choices.localTools), JsonInstant.encodeToString(choices.skills),
            JsonInstant.encodeToString(servers), JsonInstant.encodeToString(search),
            provider?.let { JsonInstant.encodeToString(it) },
        )
        return digest.digest(JsonInstant.encodeToString(inputs).toByteArray()).toHexString()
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
        val workspace = choices.workspaceId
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
