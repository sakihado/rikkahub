package me.rerere.rikkahub.data.ai.subagent

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.search.SearchServiceOptions
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType

/** Resolve only user settings. A missing explicit target must not silently send data elsewhere. */
internal fun Settings.childTarget(conversation: Conversation): ChildTarget? {
    if (conversation.config?.acp != null) return null
    val assistant = getAssistantOf(conversation)
    if (assistant.id != conversation.assistantId) return null
    val option = assistant.localTools.filterIsInstance<LocalToolOption.Subagents>().singleOrNull() ?: return null
    val model = (if (option.modelId == null) getChatModelOf(conversation) else findModelById(option.modelId)) ?: return null
    if (model.type != ModelType.CHAT || model.modelId.isBlank() || Modality.TEXT !in model.outputModalities) return null
    if (model.findProvider(providers, checkOverwrite = false)?.enabled != true) return null
    val provider = model.findProvider(providers)?.takeIf { it.enabled } ?: return null
    return ChildTarget(model, provider, assistant.streamOutput)
}

private fun Settings.childSearch() = searchServices.getOrNull(searchServiceSelected)?.takeIf {
    it is SearchServiceOptions.BingLocalOptions || it is SearchServiceOptions.TavilyOptions
}

/** Keep endpoint and local paths out of persisted messages. No headers, API keys or account tokens. */
internal fun ChildTarget.bindingId(conversation: Conversation, workspace: WorkspaceEntity?, search: SearchServiceOptions?): String {
    val endpoint = setting as? ProviderSetting.ApiKey
    val path = (setting as? ProviderSetting.OpenAI)?.let { if (it.useResponseApi) it.responsesPath else it.chatCompletionsPath }
    val route = when (setting) {
        is ProviderSetting.Google -> "google:${setting.vertexAI}:${setting.projectId}:${setting.location}:${setting.useInteractionsApi}"
        is ProviderSetting.OpenAI -> "openai:${setting.useResponseApi}"
        is ProviderSetting.Claude -> "claude"
        is ProviderSetting.ChatGPT -> "chatgpt"
        is ProviderSetting.Grok -> "grok"
    }
    val fields = listOf(
        "delegate-v1", conversation.id.toString(), conversation.assistantId.toString(), model.id.toString(),
        model.modelId, setting.id.toString(), route, endpoint?.baseUrl, path, workspace?.id, workspace?.root,
        workspace?.createdAt?.toString(), workspace?.storageMounts, workspace?.toolApprovals,
        conversation.workspaceCwd, search?.id?.toString(),
    )
    return MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(fields).toByteArray()).toHexString()
}

/** Construct AFTER filtering the parent tool table. Never pass the table itself to a child. */
internal suspend fun bindDelegation(
    settings: Settings,
    conversation: Conversation,
    parentTools: List<Tool>,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    openFiles: (WorkspaceEntity, () -> Boolean) -> ChildFiles,
    live: () -> Pair<Settings, Conversation>,
    provider: (ProviderSetting) -> Provider<ProviderSetting>,
): Tool? {
    val target = settings.childTarget(conversation) ?: return null
    val assistant = settings.getAssistantOf(conversation)
    val canCall = ModelAbility.TOOL in target.model.abilities
    val names = parentTools.filter { it.isReadOnly }.mapTo(mutableSetOf()) { it.name }
    val fileAccess = canCall && names.containsAll(listOf("workspace_read_file", "workspace_list_files", "workspace_search"))
    val workspace = if (fileAccess) assistant.workspaceId?.let { loadWorkspace(it.toString()) }?.takeIf {
        it.type == WorkspaceType.LOCAL.name && it.shellStatus == WorkspaceShellStatus.READY.name
    } else null
    val search = if (canCall && assistant.enableWebSearch && "search_web" in names) settings.childSearch() else null
    val binding = target.bindingId(conversation, workspace, search)
    fun current(): Boolean {
        val (latest, active) = live()
        if (active.id != conversation.id || active.assistantId != assistant.id || active.config?.acp != null) return false
        val now = latest.getAssistantOf(active)
        if (now.workspaceId != assistant.workspaceId || active.workspaceCwd != conversation.workspaceCwd) return false
        if (search != null && (!now.enableWebSearch || latest.childSearch() != search)) return false
        return latest.childTarget(active) == target
    }
    val files = workspace?.let { openFiles(it, ::current) }
    val searchTool = search?.let { parentTools.singleOrNull { it.name == "search_web" && it.isReadOnly && it.delegation == null } }
    val access = ChildAccess(files, searchTool, ::current)
    return SubagentRuntime(target, provider(target.setting), access).delegateTool(binding)
}

internal fun WorkspaceRepository.childFiles(expected: WorkspaceEntity, cwd: String?, current: () -> Boolean) = ChildFiles(
    discover = { discover(expected, it, current) },
    read = { readDiscoveredText(expected, it, current) },
    confirmRead = resolveWorkspaceToolApproval("workspace_read_file", expected.toolApprovalOverrides()),
    cwd = cwd,
)
