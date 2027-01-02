package me.rerere.rikkahub.service

import me.rerere.ai.provider.ReasoningOptions
import me.rerere.ai.provider.reasoningOptions
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.ai.resolveTools
import me.rerere.rikkahub.data.ai.ToolResolution
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.subagent.displayLabel
import me.rerere.rikkahub.service.acp.validAcpDirectory
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.Selection

/** Chosen values and sources stay distinct from the tools a normal local request can expose.
 * An exposed function is never pre-approved: the execution policy still sees the actual arguments. */
class ConversationOptions internal constructor(
    val selected: ConversationConfig,
    val reasoning: ReasoningOptions?,
    val canSwitch: Boolean,
    val canReapply: Boolean,
    val unavailable: List<String>,
    val restore: List<Choice>,
    val environment: ToolEnvironment,
    val exposed: Exposure,
    internal val resolution: ToolResolution,
    val shieldModes: Set<HostAccess>,
    val canEnableAcp: Boolean,
    val canGenerate: Boolean,
    val modelUnavailable: Boolean,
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

internal fun ConversationConfig.chatTools(resources: LocalResources, searchOnly: Boolean = false) =
    // ChatToolFactory always registers conversation_history and session_state on a capable model.
    resources.target.resolveTools(searchMode, resources.search != null, needsFunctions = true, searchOnly = searchOnly)

private val SERVER_NAME = Regex("[a-zA-Z0-9]+")

/** Lightweight query for the composer and connected observers. No tool probing, legacy
 * history scan or model request. The full options query uses the very same projection. */
internal fun Conversation.nextReasoning(resources: LocalResources) = resources.target?.let {
    it.setting.reasoningOptions(resources.bind(this).params(), it.capabilities)
}

internal fun Conversation.options(
    inputs: LocalOptions,
    canSwitch: Boolean,
    environment: ToolEnvironment,
): ConversationOptions {
    val config = checkNotNull(config)
    val resources = inputs.resources
    val acp = config.acp
    val target = resources.target
    val capabilities = target?.capabilities
    val enabled = driver() == TurnDriver.CLIENT && target != null
    val modelUnavailable = acp == null && !enabled && config.localProblem == null
    val resolution = config.chatTools(resources, inputs.searchOnly)
    val functions = resolution.functions
    val searchUnavailable = resolution.searchUnavailable
    val canHost = environment.workspaceReady && environment.localWorkspace && environment.hostSupported && acp == null
    val host = canHost && environment.hostReady && config.workspaceHostAccess
    val canAcp = environment.workspaceReady && environment.localWorkspace && !config.workspaceHostAccess && validAcpDirectory(workspaceCwd)
    val modes = if (canHost && config.localProblem == null) HostAccess.entries.toSet() else setOf(HostAccess.OFF)
    val reasons = mutableListOf<String>()
    config.localProblem?.let(reasons::add)
    if (config.workspaceId != null && !environment.workspaceReady) reasons += "工作区不可用"
    if (acp != null) {
        reasons += "ACP 不使用本地模型与工具"
        if (!acp.readyForTurn() || !canAcp) reasons += "ACP 需要重置或重新选择工作区"
    } else if (modelUnavailable) reasons += "模型或渠道不可用，请重新选择"
    else if (enabled && capabilities?.supportsFunctions != true) reasons += "当前模型不支持函数工具"
    if (config.workspaceHostAccess && !host) reasons += "当前环境不支持宿主访问或尚未授权"
    if (searchUnavailable != null) reasons += searchUnavailable
    if (resolution.suppressed.isNotEmpty()) reasons += "本轮工具组合无法提供：${resolution.suppressed.joinToString()}"
    val child = resources.child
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
    val servers = resources.servers.filter { it.id in config.servers && it.commonOptions.enable }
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
    val exposed = Exposure(
        functions = functions,
        local = local,
        servers = if (functions) tools else emptyMap(),
        skills = if (functions) config.skills.intersect(environment.skills) else emptySet(),
        search = resolution.search,
        searchUnavailable = searchUnavailable,
        workspace = functions && environment.workspaceReady,
        host = enabled && !inputs.searchOnly && host,
        memory = functions && resources.access.memoryId != null,
        history = functions && resources.access.historyScope != null,
        book = functions && capabilities?.book != null,
    )
    return ConversationOptions(
        selected = config,
        reasoning = nextReasoning(resources),
        canSwitch = canSwitch,
        canReapply = inputs.canReapply,
        unavailable = reasons,
        restore = config.restoreChoices(),
        environment = environment,
        exposed = exposed,
        resolution = resolution,
        shieldModes = modes,
        canEnableAcp = canAcp && canSwitch,
        canGenerate = if (driver() == TurnDriver.CLIENT) enabled else canAcp && acp?.readyForTurn() == true,
        modelUnavailable = modelUnavailable,
        canCompress = enabled,
        supportsBuiltInSearch = capabilities?.supportsBuiltInSearch == true,
        availableModels = inputs.models.keys,
        delegateLabel = child?.displayLabel(),
        warnUnsupportedTools = enabled && capabilities?.supportsFunctions != true && (config.web || config.localTools.isNotEmpty() || config.servers.isNotEmpty() || config.skills.isNotEmpty()),
    )
}
