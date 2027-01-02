package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.LiveTurn
import me.rerere.rikkahub.data.ai.SystemPromptVariables
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.tools.RequestCompactionTool
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.workspace.WorkspaceLayout
import kotlin.uuid.Uuid

/**
 * Environment of a local turn, separate from its model. Folder membership, the last-used preset
 * and folder edits are NOT execution inputs; retained supplemental instructions belong to the chat.
 * Do not serialize this object: the supplementary prompt belongs in the parent's system channel.
 */
class LocalTurnScope internal constructor(val resources: LocalResources, source: Conversation) {
    val binding = resources.bind(source)
    val choices get() = binding.choices
    val memoryId get() = binding.access.memoryId
    val historyScope get() = binding.access.historyScope
    private val servers = resources.servers
    private val search = resources.search
    private val customPrompt = source.activeCustomSystemPrompt
    val projectPrompt = choices.projectPrompt
    val cwd = source.workspaceCwd
    val hostAccess = source.workspaceHostAccess
    private val excluded = source.contextState.excludedMessages
    @Volatile internal var research: ContextResearch? = null
        get() = field?.takeIf { it.active }
    fun recordRead(page: me.rerere.rikkahub.data.ai.history.ConversationHistoryRead) = research?.read(page)
    val sessionState = SessionStateTool { research }
    val compaction = RequestCompactionTool()

    fun systemPrompt(variables: SystemPromptVariables): String =
        variables.resolve(binding.role, customPrompt, projectPrompt)

    fun currentHistory(live: LiveTurn, regenerateNodeId: Uuid?, replyId: Uuid?): ContextHistory {
        val (resources, chat) = live()
        check(requestCurrent(resources, chat)) { "Conversation changed" }
        val state = chat.contextState
        return ContextHistory(ContextHistory.recallBranch(chat, regenerateNodeId, replyId),
            if (excluded.isEmpty()) state else state.copy(excludedMessages = state.excludedMessages + excluded),
            access = binding.access)
    }

    fun requestCurrent(resources: LocalResources, current: Conversation, checkSearch: Boolean = false): Boolean =
        binding.current(current, resources.target, resources.access) && (!checkSearch || searchAllowed(resources, current))

    fun isCurrent(resources: LocalResources, current: Conversation): Boolean = requestCurrent(resources, current) &&
        current.config?.workspaceId == choices.workspaceId && current.workspaceCwd == cwd &&
        (!hostAccess || current.workspaceHostAccess)

    fun localCurrent(resources: LocalResources, current: Conversation, option: LocalToolOption): Boolean {
        val effective = current.config ?: return false
        return option in choices.localTools && option in effective.localTools &&
            (option != LocalToolOption.AndroidShell || isCurrent(resources, current))
    }

    fun searchCurrent(resources: LocalResources, current: Conversation) = requestCurrent(resources, current, checkSearch = true)

    private fun searchAllowed(resources: LocalResources, current: Conversation): Boolean {
        val config = current.config ?: return false
        return binding.searchCurrent(config, search != null && resources.search == search && config.searchService == search.id)
    }

    fun historyCurrent(resources: LocalResources) = historyScope != null && historyScope == resources.access.historyScope

    fun serverCurrent(resources: LocalResources, current: Conversation, id: Uuid, name: String): Boolean {
        if (id !in current.config?.servers.orEmpty()) return false
        val expected = servers.singleOrNull { it.id == id }?.forCall(name) ?: return false
        return expected == resources.servers.singleOrNull { it.id == id }?.forCall(name)
    }

    fun toolBinding(name: String, resource: String? = null) = binding.toolBinding(name, resource)

    private fun checked(live: LiveTurn): Conversation {
        val (resources, current) = live()
        check(isCurrent(resources, current)) { "Conversation environment changed; start a new turn." }
        return current
    }

    fun history(live: LiveTurn, regenerateNodeId: Uuid?, replyId: Uuid?) =
        currentHistory(live, regenerateNodeId, replyId).modelBranch

    /** Resolve only the layout, never connect to SSH, read project files or probe the host. */
    suspend fun handoff(
        live: LiveTurn,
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
            regenerateNodeId, replyId(), workspaceLayout = visible, excludedAtStart = excluded, access = binding.access,
        )
    }
}

/** Changes to other functions on the same MCP server do not invalidate this invocation. */
fun McpServerConfig.forCall(name: String): McpServerConfig? {
    val tool = commonOptions.tools.singleOrNull { it.name == name } ?: return null
    if (!commonOptions.enable || !tool.enable) return null
    return clone(commonOptions = commonOptions.copy(tools = listOf(tool)))
}
