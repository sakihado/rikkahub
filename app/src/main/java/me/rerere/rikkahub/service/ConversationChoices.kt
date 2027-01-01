package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.availableOn
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ModelReference
import me.rerere.rikkahub.data.model.Overrides
import me.rerere.rikkahub.data.model.SearchCommand
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.model.applyDefaults
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.key
import me.rerere.rikkahub.data.model.modelSearch
import me.rerere.rikkahub.data.model.rebind
import me.rerere.rikkahub.data.model.selectedModel
import me.rerere.rikkahub.data.model.withSearchDefault
import me.rerere.rikkahub.data.model.withoutPrivileges
import kotlin.uuid.Uuid

/** Null toggle = inherit. A Target(null) explicitly follows the parent model. */
sealed interface Choice : ConversationAction {
    data class Local(val option: LocalToolOption, val enabled: Boolean?) : Choice
    data class Target(val model: Uuid?) : Choice
    data class Server(val id: Uuid, val enabled: Boolean?) : Choice
    data class Skill(val name: String, val enabled: Boolean?) : Choice
    data class Quick(val id: Uuid, val enabled: Boolean?) : Choice
    data class Workspace(val id: Uuid?) : Choice
    data class Restore(val field: Field) : Choice
    enum class Field { MODEL, REASONING, SEARCH, TARGET, SEARCH_SERVICE }
    data object ReapplyTools : Choice
    data class Shield(val mode: HostAccess, val workspace: Uuid?) : Choice
}

enum class HostAccess { OFF, PROBE, SHELL }
val Conversation.hostAccess: HostAccess get() = when {
    !workspaceHostAccess -> HostAccess.OFF
    config?.androidShell == true -> HostAccess.SHELL
    else -> HostAccess.PROBE
}

internal fun Settings.selectableModel(id: Uuid) = requireNotNull(providers.firstNotNullOfOrNull { owner ->
    owner.models.firstOrNull { it.id == id && it.availableOn(owner) }
}) { "请选择可用的聊天模型" }

internal fun Conversation.choose(settings: Settings, change: Choice): Conversation {
    val base = bindConfig(settings)
    var config = checkNotNull(base.config)
    val selected = (change as? ConversationAction.Configure)?.modelId?.let(settings::selectableModel)
    val model = when (change) {
        is ConversationAction.Configure -> selected?.id ?: config.modelId
        Choice.Restore(Choice.Field.MODEL) -> config.chatModelId
        else -> config.modelId
    }
    if (model != config.modelId) {
        config = config.withSearchDefault(settings.modelSearch(model)).copy(
            overrides = config.overrides.copy(web = null, builtIn = null),
        )
    } else if (selected != null && settings.selectedModel(config) == null) {
        // The entry is selectable, but its actual channel no longer matches the saved pin.
        // Replace the fallback baseline, not the user's explicit search override.
        config = config.withSearchDefault(selected.searchDefault)
    }
    val o = config.overrides
    var explicitSearch = false
    fun search(web: Boolean?, builtIn: Boolean?): Overrides {
        if (web == null && builtIn == null) return o
        // Legacy one-flag commands are a selection, not two independent permissions.
        explicitSearch = true
        return o.copy(web = web == true && builtIn != true, builtIn = builtIn == true)
    }
    val next = when (change) {
        is ConversationAction.Configure -> {
            var servers = o.servers
            change.searchService?.let { id -> require(settings.searchServices.any { it.id == id }) }
            change.server?.let { server ->
                require(settings.mcpServers.any { it.id == server.id })
                servers = servers.set(server.id, server.enabled)
            }
            val quick = change.quick?.let { message ->
                require(settings.quickMessages.any { it.id == message.id })
                o.quickMessages.set(message.id, message.enabled)
            }
            search(change.web, change.builtIn).copy(
                searchService = change.searchService ?: o.searchService, quickMessages = quick ?: o.quickMessages,
                providerId = if (selected == null) o.providerId else selected.providerOverwrite?.id,
                model = change.modelId ?: o.model, reasoning = change.reasoning ?: o.reasoning, servers = servers,
            )
        }
        is ConversationAction.Search -> search(change.web, change.builtIn)
        is Choice.Local -> {
            require(change.option != LocalToolOption.AndroidShell) { "请使用盾牌选择宿主能力" }
            o.copy(local = o.local.set(change.option.key, change.enabled))
        }
        is Choice.Server -> o.copy(servers = o.servers.set(change.id, change.enabled))
        is Choice.Skill -> o.copy(skills = o.skills.set(change.name, change.enabled))
        is Choice.Quick -> o.copy(quickMessages = o.quickMessages.set(change.id, change.enabled))
        is Choice.Target -> {
            val providerId = change.model?.let { settings.selectableModel(it).providerOverwrite?.id }
            o.copy(target = ModelReference(change.model, providerId))
        }
        is Choice.Restore -> when (change.field) {
            Choice.Field.MODEL -> o.copy(model = null, providerId = null)
            Choice.Field.REASONING -> o.copy(reasoning = null)
            Choice.Field.SEARCH_SERVICE -> o.copy(searchService = null)
            Choice.Field.SEARCH -> {
                explicitSearch = true
                o.copy(web = null, builtIn = null)
            }
            Choice.Field.TARGET -> o.copy(target = null)
        }
        is Choice.Workspace -> return if (config.workspaceId == change.id) base else base.copy(
            config = config.withoutPrivileges().copy(workspaceId = change.id), workspaceCwd = null,
        )
        is Choice.Shield -> {
            val enabled = change.mode != HostAccess.OFF
            check(!enabled || (config.acp == null && change.workspace != null && config.workspaceId == change.workspace)) {
                "工作区已变更，或正在使用 ACP"
            }
            return base.copy(config = config.copy(workspaceHostAccess = enabled, androidShell = change.mode == HostAccess.SHELL))
        }
        Choice.ReapplyTools -> {
            val preset = checkNotNull(settings.getAssistantById(assistantId)) { "预设已删除，请重新选择" }
            val defaults = config.applyDefaults(preset, settings, false, settings.modelSearch(config))
            return base.copy(config = defaults.copy(
                searchCommand = SearchCommand(defaults.searchMode),
                defaultSearchService = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id,
            ))
        }
    }
    val result = config.copy(overrides = next)
    return base.copy(config = if (explicitSearch) result.copy(searchCommand = SearchCommand(result.searchMode)) else result)
}

/** A preview is a local capability, not a client-supplied replacement conversation. */
class PresetPreview internal constructor(
    val id: Uuid,
    val name: String,
    val tools: List<LocalToolOption>,
    val search: SearchMode,
    val impact: Impact,
    val prompt: Prompt,
    val servers: Set<Uuid>,
    val skills: Set<String>,
    private val confirm: (Settings, Conversation) -> Conversation?,
) {
    enum class Prompt { KEEP_OVERRIDE, USE_TEMPLATE, KEEP_INACTIVE }

    data class Impact(val searchUnavailable: String?, val memoryAuthorized: Boolean, val historyAuthorized: Boolean)
    val searchUnavailable get() = impact.searchUnavailable

    internal fun commit(settings: Settings, current: Conversation): Conversation =
        checkNotNull(confirm(settings, current)) { "预览已过期，请重新确认" }
}

private fun Conversation.presetImpact(settings: Settings): PresetPreview.Impact {
    val resources = settings.localResources(this, includeLegacyMemory = false)
    return PresetPreview.Impact(
        searchUnavailable = checkNotNull(config).chatTools(resources).searchUnavailable,
        memoryAuthorized = resources.access.memoryId != null,
        historyAuthorized = resources.access.historyScope != null,
    )
}

internal fun Conversation.preview(settings: Settings, id: Uuid): PresetPreview {
    val original = settings.getAssistantById(assistantId)
    val target = checkNotNull(settings.getAssistantById(id)) { "预设已删除，请重新选择" }
    val merged = rebind(settings, target)
    val config = checkNotNull(merged.config)
    val impact = merged.presetImpact(settings)
    val prompt = when {
        merged.activeCustomSystemPrompt != null -> PresetPreview.Prompt.KEEP_OVERRIDE
        !merged.customSystemPrompt.isNullOrBlank() -> PresetPreview.Prompt.KEEP_INACTIVE
        else -> PresetPreview.Prompt.USE_TEMPLATE
    }
    return PresetPreview(id, target.name, config.localTools, config.searchMode, impact, prompt, config.servers, config.skills) { latest, current ->
        if (current !== this || latest.getAssistantById(id) != target || latest.getAssistantById(assistantId) != original) {
            null
        } else {
            // Model defaults and search availability may change without either preset changing.
            // Recompute on committed once, and only commit that exact checked result.
            current.rebind(latest, target).takeIf { it.config == config && it.presetImpact(latest) == impact }
        }
    }
}

internal enum class Revocation { WORKSPACE, SHELL, DIAGNOSTICS }

internal fun Conversation.revocations(next: Conversation): Set<Revocation> = buildSet {
    if (config?.workspaceId != next.config?.workspaceId || config?.acp != next.config?.acp || assistantId != next.assistantId) {
        add(Revocation.WORKSPACE)
    } else {
        if (next.hostAccess < hostAccess) add(Revocation.SHELL)
        if (LocalToolOption.SessionDiagnostics in config?.localTools.orEmpty() &&
            LocalToolOption.SessionDiagnostics !in next.config?.localTools.orEmpty()) add(Revocation.DIAGNOSTICS)
    }
}
