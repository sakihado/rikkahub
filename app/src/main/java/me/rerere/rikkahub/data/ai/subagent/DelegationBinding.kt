package me.rerere.rikkahub.data.ai.subagent

import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.bindConfig
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.search.SearchServiceOptions
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType

/** Resolve only user settings. A missing explicit target must not silently send data elsewhere. */
internal fun Settings.childTarget(conversation: Conversation): LocalExecutionTarget? {
    if (conversation.config?.acp != null) return null
    val assistant = getAssistantById(conversation.assistantId) ?: return null
    val config = checkNotNull(conversation.bindConfig(this).config)
    val option = config.localTools.filterIsInstance<LocalToolOption.Subagents>().singleOrNull() ?: return null
    val target = localTarget(conversation, assistant.streamOutput, option.modelId) ?: return null
    val model = target.model
    return target.takeIf { Modality.TEXT in model.outputModalities }
}

internal fun LocalExecutionTarget.displayLabel(): String = listOf(setting.name.bounded(72), model.modelId.bounded(128))
    .filter { it.isNotBlank() }.joinToString(" · ")

/** A historical citation must not silently follow a rebind, root replacement or new mount. */
internal fun WorkspaceEntity.sourceRef(): String {
    val identity = listOf(id, type, createdAt.toString(), root, storageMounts)
    return MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(identity).toByteArray()).toHexString()
}

private fun Settings.childSearch(id: kotlin.uuid.Uuid?) = searchServices.find { it.id == id }?.takeIf {
    it is SearchServiceOptions.BingLocalOptions || it is SearchServiceOptions.TavilyOptions
}

/** Keep endpoint and local paths out of persisted messages. No headers, API keys or account tokens. */
internal fun LocalExecutionTarget.bindingId(
    conversation: Conversation,
    workspace: WorkspaceEntity?,
    search: SearchServiceOptions?,
    boundWorkspace: kotlin.uuid.Uuid? = conversation.config?.workspaceId,
): String {
    val fields = mutableListOf(
        "delegate-v2", conversation.id.toString(), conversation.assistantId.toString(), routeKey(),
        workspace?.id, workspace?.root,
        workspace?.createdAt?.toString(), workspace?.storageMounts, workspace?.let { resolveWorkspaceToolApproval("workspace_read_file", it.toolApprovalOverrides()).toString() },
        conversation.workspaceCwd, search?.let { JsonInstant.encodeToString(it) },
    )
    // Membership is not authority. Bind the creation snapshot, even when the worker has no file tools.
    conversation.config?.projectPrompt?.let { fields.add("project:$it") }
    if (workspace == null) boundWorkspace?.let { fields.add("workspace:$it") }
    // The approval may survive a turn rebuild. This is a binding, not a grant to the worker.
    if (conversation.workspaceHostAccess) fields.add("host-enabled")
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
    scope: LocalTurnScope = LocalTurnScope(settings, conversation),
    provider: (ProviderSetting) -> Provider<ProviderSetting>,
): Tool? {
    val target = settings.childTarget(conversation) ?: return null
    val choices = scope.choices
    val canCall = ModelAbility.TOOL in target.model.abilities
    val names = parentTools.filter { it.isReadOnly }.mapTo(mutableSetOf()) { it.name }
    val fileAccess = canCall && names.containsAll(listOf("workspace_read_file", "workspace_list_files", "workspace_search"))
    val workspace = if (fileAccess) choices.workspaceId?.let { loadWorkspace(it.toString()) }?.takeIf {
        it.id == choices.workspaceId.toString() && it.type == WorkspaceType.LOCAL.name &&
            it.shellStatus == WorkspaceShellStatus.READY.name
    } else null
    val search = if (canCall && choices.web && "search_web" in names) settings.childSearch(choices.searchService) else null
    val binding = scope.toolBinding("delegate_task", target.bindingId(conversation, workspace, search, choices.workspaceId))
    val childRoute = target.routeKey()
    fun current(): Boolean {
        val (latest, active) = live()
        if (!scope.requestCurrent(latest, active)) return false
        if (!scope.localCurrent(latest, active, LocalToolOption.Subagents(choices.delegationTarget))) return false
        // Follow-parent was resolved when this turn started, not when the child happens to run.
        return latest.localTarget(active, target.stream, target.model.id)?.routeKey() == childRoute
    }
    fun workspaceCurrent() = live().let { (s, c) -> scope.isCurrent(s, c) }
    val files = workspace?.let { openFiles(it) { current() && workspaceCurrent() } }
    val searchTool = search?.let { parentTools.singleOrNull { it.name == "search_web" && it.isReadOnly && it.delegation == null } }
    val access = ChildAccess(files, searchTool, profileCurrent = { task ->
        when {
            task.profile == "research" -> live().let { (s, c) -> scope.searchCurrent(s, c) }
            directory(task) != null -> workspaceCurrent()
            else -> true
        }
    }, isCurrent = ::current)
    return SubagentRuntime(target, provider(target.setting), access).delegateTool(binding, workspace?.sourceRef())
}

internal fun WorkspaceRepository.childFiles(expected: WorkspaceEntity, cwd: String?, current: () -> Boolean) = ChildFiles(
    discover = { discover(expected, it, current) },
    read = { readDiscoveredText(expected, it, current) },
    confirmRead = resolveWorkspaceToolApproval("workspace_read_file", expected.toolApprovalOverrides()),
    cwd = cwd,
)
