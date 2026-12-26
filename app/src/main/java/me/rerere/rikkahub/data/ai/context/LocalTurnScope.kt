package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.tools.RequestCompactionTool
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.utils.JsonInstant
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.service.searchUnavailable
import me.rerere.ai.provider.ProviderCapabilities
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
    private val search = settings.searchServices.singleOrNull { it.id == choices.searchService }?.takeIf { choices.web }
    private val route = settings.localTarget(source, false, choices.modelId)?.routeKey()
    val projectPrompt = source.config?.projectPrompt
    val cwd = source.workspaceCwd
    val hostAccess = source.workspaceHostAccess && !me.rerere.rikkahub.BuildConfig.IS_PLAY_STORE
    private val conversationId = source.id
    private val presetId = source.assistantId
    private val excluded = source.contextState.excludedMessages
    val sessionState = SessionStateTool()
    val compaction = RequestCompactionTool()

    fun currentHistory(live: () -> Pair<Settings, Conversation>, regenerateNodeId: Uuid?, replyId: Uuid?): ContextHistory {
        val (settings, chat) = live()
        check(requestCurrent(settings, chat)) { "Conversation changed" }
        val state = chat.contextState
        return ContextHistory(ContextHistory.recallBranch(chat, regenerateNodeId, replyId),
            if (excluded.isEmpty()) state else state.copy(excludedMessages = state.excludedMessages + excluded))
    }

    // A chat model selection is a next-turn preference. Its original endpoint must still be valid.
    fun requestCurrent(settings: Settings, current: Conversation, checkSearch: Boolean = false): Boolean {
        if (current.id != conversationId || current.assistantId != presetId || current.config?.acp != null ||
            current.config?.projectPrompt != projectPrompt || current.dataScopeId != dataScope) return false
        val role = settings.getAssistantById(presetId) ?: return false
        if (role.customHeaders != assistant.customHeaders) return false
        if (memoryId != null && (!role.enableMemory || role.memoryId != memoryId)) return false
        val target = settings.localTarget(current, false, choices.modelId) ?: return false
        return target.routeKey() == route && (!checkSearch || searchCurrent(settings, current, target.capabilities))
    }

    fun isCurrent(settings: Settings, current: Conversation): Boolean = requestCurrent(settings, current) &&
        current.bindConfig(settings).config?.workspaceId == choices.workspaceId && current.workspaceCwd == cwd &&
        (!hostAccess || current.workspaceHostAccess)

    fun localCurrent(settings: Settings, current: Conversation, option: LocalToolOption): Boolean {
        val effective = current.bindConfig(settings).config ?: return false
        return option in choices.localTools && option in effective.localTools &&
            (option != LocalToolOption.AndroidShell || isCurrent(settings, current))
    }

    fun searchCurrent(settings: Settings, current: Conversation) = requestCurrent(settings, current, checkSearch = true)

    private fun searchCurrent(settings: Settings, current: Conversation, capabilities: ProviderCapabilities): Boolean {
        val effective = current.bindConfig(settings).config ?: return false
        // Only explicit commands revoke active search, not the next model's defaults.
        if (choices.searchCommand !== effective.searchCommand && effective.searchCommand?.mode != choices.searchMode) return false
        if (choices.searchUnavailable(settings, capabilities) != null) return false
        return when (choices.searchMode) {
            SearchMode.OFF -> false
            SearchMode.BUILT_IN -> true
            SearchMode.EXTERNAL -> search != null && search == settings.searchServices.singleOrNull { it.id == effective.searchService }
        }
    }

    fun historyCurrent(settings: Settings) = historyScope != null &&
        settings.getAssistantById(presetId)?.enableRecentChatsReference == true

    fun serverCurrent(settings: Settings, current: Conversation, id: Uuid, name: String): Boolean {
        if (id !in current.config?.servers.orEmpty()) return false
        val expected = servers.singleOrNull { it.id == id }?.forCall(name) ?: return false
        return expected == settings.mcpServers.singleOrNull { it.id == id }?.forCall(name)
    }

    // A restored approval must refer to this one capability, not a digest of the whole tool table.
    fun toolBinding(name: String, resource: String? = null): String = fingerprint(JsonInstant.encodeToString(listOf(
        "call-v2", conversationId.toString(), presetId.toString(), choices.modelId?.toString(), route,
        JsonInstant.encodeToString(assistant.customHeaders), name, resource,
    )))

    private fun checked(live: () -> Pair<Settings, Conversation>): Conversation {
        val (settings, current) = live()
        check(isCurrent(settings, current)) { "Conversation environment changed; start a new turn." }
        return current
    }

    fun history(live: () -> Pair<Settings, Conversation>, regenerateNodeId: Uuid?, replyId: Uuid?) =
        currentHistory(live, regenerateNodeId, replyId).modelBranch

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

/** Changes to other functions on the same MCP server do not invalidate this invocation. */
internal fun McpServerConfig.forCall(name: String): McpServerConfig? {
    val tool = commonOptions.tools.singleOrNull { it.name == name } ?: return null
    if (!commonOptions.enable || !tool.enable) return null
    return clone(commonOptions = commonOptions.copy(tools = listOf(tool)))
}
