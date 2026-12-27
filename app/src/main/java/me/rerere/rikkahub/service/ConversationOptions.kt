package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.availableOn
import me.rerere.rikkahub.data.ai.subagent.displayLabel
import me.rerere.rikkahub.service.acp.validAcpDirectory
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.subagent.childTarget
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.BindingProblem
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.Selection
import me.rerere.rikkahub.data.model.bindConfig

/** Chosen values and sources stay distinct from the tools a normal local request can expose.
 * An exposed function is never pre-approved: the execution policy still sees the actual arguments. */
class ConversationOptions internal constructor(
    val selected: ConversationConfig,
    val canSwitch: Boolean,
    val canReapply: Boolean,
    val unavailable: List<String>,
    val restore: List<Choice>,
    val environment: ToolEnvironment,
    val exposed: Exposure,
    val shieldModes: Set<HostAccess>,
    val canEnableAcp: Boolean,
    val canGenerate: Boolean,
    val canCompress: Boolean,
    val supportsBuiltInSearch: Boolean,
    val availableModels: Set<Uuid>,
    val delegateLabel: String?,
    val warnUnsupportedTools: Boolean,
) {
    enum class Source { BASELINE, OVERRIDE }

    /** A null target with OVERRIDE means explicitly following the parent. */
    fun source(reset: Choice): Source = if (reset in restore) Source.OVERRIDE else Source.BASELINE
    val effectiveDelegateModel get() = selected.delegationTarget ?: selected.modelId
}

data class ToolEnvironment(
    val workspaceReady: Boolean = false,
    internal val workspaceKey: String? = null,
    val localWorkspace: Boolean = false,
    val hostSupported: Boolean = false,
    val hostReady: Boolean = false,
    val rootAvailable: Boolean = false,
    val phoneAvailable: Boolean = false,
    val skills: Set<String> = emptySet(),
    val connectedServers: Set<Uuid> = emptySet(),
)

data class Exposure(
    val functions: Boolean,
    val local: List<LocalToolOption>,
    val servers: Map<Uuid, Set<String>>,
    val skills: Set<String>,
    val search: SearchMode,
    val searchUnavailable: String?,
    val workspace: Boolean,
    val host: Boolean,
    val memory: Boolean,
    val history: Boolean,
    val book: Boolean,
)

/** The keys of these commands are precisely the manually selected fields, including explicit off. */
internal fun ConversationConfig.restoreChoices(): List<Choice> = buildList {
    fun scalar(field: Choice.Field, value: Any?) {
        if (value != null) add(Choice.Restore(field))
    }
    fun <T> entries(values: Selection<T>, command: (T) -> Choice) {
        for (key in values.enabled + values.disabled) add(command(key))
    }
    scalar(Choice.Field.MODEL, overrides.model)
    scalar(Choice.Field.REASONING, overrides.reasoning)
    scalar(Choice.Field.SEARCH, overrides.web ?: overrides.builtIn)
    scalar(Choice.Field.SEARCH_SERVICE, overrides.searchService)
    scalar(Choice.Field.TARGET, overrides.target)
    entries(overrides.local) { Choice.Local(it, null) }
    entries(overrides.servers) { Choice.Server(it, null) }
    entries(overrides.skills) { Choice.Skill(it, null) }
    entries(overrides.quickMessages) { Choice.Quick(it, null) }
}

// conversation_history is always registered for local chat with function support.
internal fun ConversationConfig.searchUnavailable(settings: Settings, capabilities: ProviderCapabilities?): String? = when {
    searchMode == SearchMode.OFF -> null
    capabilities == null -> "当前会话无法使用本地模型搜索"
    builtIn && (!capabilities.supportsBuiltInSearch || !capabilities.allowsBuiltInTools(capabilities.supportsFunctions)) ->
        "内置搜索不适用于当前协议或工具兼容模式"
    web && !capabilities.supportsFunctions -> "外部搜索需要模型支持函数工具"
    web && settings.searchServices.singleOrNull { it.id == searchService } == null -> "所选搜索服务不可用"
    else -> null
}

private val SERVER_NAME = Regex("[a-zA-Z0-9]+")

internal fun Conversation.options(
    settings: Settings,
    canSwitch: Boolean,
    environment: ToolEnvironment,
    executionTarget: LocalExecutionTarget? = null,
): ConversationOptions {
    val chat = bindConfig(settings)
    val config = checkNotNull(chat.config)
    val role = settings.getAssistantById(assistantId)
    val acp = config.acp
    val target = executionTarget ?: settings.localTarget(chat, stream = false)
    val capabilities = target?.capabilities
    val enabled = role != null && target != null
    val functions = enabled && capabilities?.supportsFunctions == true
    val searchUnavailable = config.searchUnavailable(settings, capabilities.takeIf { enabled })
    val canHost = environment.workspaceReady && environment.localWorkspace && environment.hostSupported && acp == null
    val host = canHost && environment.hostReady && config.workspaceHostAccess
    val canAcp = environment.workspaceReady && environment.localWorkspace && !config.workspaceHostAccess && validAcpDirectory(workspaceCwd)
    val modes = if (canHost && role != null) HostAccess.entries.toSet() else setOf(HostAccess.OFF)
    val reasons = mutableListOf<String>()
    when (config.bindingProblem) {
        BindingProblem.DAMAGED_CONFIG -> reasons += "会话配置损坏，已保留原件，请重新选择预设和模型"
        BindingProblem.MISSING_PRESET -> reasons += "缺少原预设，无法补齐会话配置，请重新选择预设"
        null -> if (role == null) reasons += "预设已删除，请重新选择"
    }
    if (role == null && config.role?.requiresConnectionParameters == true) {
        reasons += "原预设含自定义请求参数，请核对模型连接"
    }
    if (config.workspaceId != null && !environment.workspaceReady) reasons += "工作区不可用"
    if (acp != null) {
        reasons += "ACP 不使用本地模型与工具"
        if (acp.needsReset || !canAcp) reasons += "ACP 需要重置或重新选择工作区"
    } else if (target == null) reasons += "模型已移除或停用，请重新选择"
    else if (enabled && !functions) reasons += "当前模型不支持函数工具"
    if (config.workspaceHostAccess && !host) reasons += "当前环境不支持宿主访问或尚未授权"
    if (searchUnavailable != null) reasons += searchUnavailable
    val child = settings.childTarget(chat)
    val local = config.localTools.filter { option ->
        val reason = when (option) {
            LocalToolOption.AndroidShell -> if (!host) "Android Shell 不可用" else null
            LocalToolOption.PhoneUse -> if (!environment.phoneAvailable) "手机操作需要受支持的渠道及悬浮窗" else null
            is LocalToolOption.Subagents -> if (child == null) "委派目标不可用" else null
            else -> null
        }
        if (reason != null) reasons += reason
        functions && reason == null
    }
    val servers = settings.mcpServers.filter { it.id in config.servers && it.commonOptions.enable }
    val names = servers.groupingBy { it.commonOptions.name }.eachCount()
    val ids = servers.groupingBy { it.id }.eachCount()
    val tools = buildMap {
        for (server in servers) {
            val spec = server.commonOptions
            if (ids[server.id] != 1 || names[spec.name] != 1 || !spec.name.matches(SERVER_NAME)) continue
            if (server.id !in environment.connectedServers) continue
            val counts = spec.tools.groupingBy { it.name }.eachCount()
            val available = spec.tools.filter { it.enable && it.name.isNotBlank() && counts[it.name] == 1 }
                .mapTo(linkedSetOf()) { it.name }
            if (available.isNotEmpty()) put(server.id, available)
        }
    }
    if (!tools.keys.containsAll(config.servers)) reasons += "部分 MCP 未连接、名称无效或没有可用工具"
    if (!environment.skills.containsAll(config.skills)) reasons += "部分技能不可用"
    val inScope = dataScopeId == assistantId
    val exposed = Exposure(
        functions = functions,
        local = local,
        servers = if (functions) tools else emptyMap(),
        skills = if (functions) config.skills.intersect(environment.skills) else emptySet(),
        search = if (searchUnavailable == null) config.searchMode else SearchMode.OFF,
        searchUnavailable = searchUnavailable,
        workspace = functions && environment.workspaceReady,
        host = enabled && host,
        memory = functions && inScope && role.enableMemory,
        history = functions && inScope && role.enableRecentChatsReference,
        book = functions && capabilities?.book != null,
    )
    return ConversationOptions(
        selected = config,
        canSwitch = canSwitch,
        canReapply = role != null,
        unavailable = reasons,
        restore = config.restoreChoices(),
        environment = environment,
        exposed = exposed,
        shieldModes = modes,
        canEnableAcp = canAcp && canSwitch,
        canGenerate = if (acp == null) enabled else canAcp && !acp.needsReset && acp.backendId == me.rerere.rikkahub.data.model.AcpConfig.LOCAL,
        canCompress = enabled,
        supportsBuiltInSearch = capabilities?.supportsBuiltInSearch == true,
        availableModels = settings.providers.flatMapTo(linkedSetOf()) { owner ->
            owner.models.mapNotNull { if (it.availableOn(owner)) it.id else null }
        },
        delegateLabel = child?.displayLabel(),
        warnUnsupportedTools = enabled && !functions && (config.web || config.localTools.isNotEmpty() || config.servers.isNotEmpty() || config.skills.isNotEmpty()),
    )
}
