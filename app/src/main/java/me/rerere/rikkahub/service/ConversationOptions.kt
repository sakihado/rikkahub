package me.rerere.rikkahub.service

import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.subagent.childTarget
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.Selection
import me.rerere.rikkahub.data.model.bindConfig

/** Read-only local query. No preset, provider or message tree is a write payload. */
class ConversationOptions internal constructor(
    val selected: ConversationConfig,
    val canSwitch: Boolean,
    val canReapply: Boolean,
    val unavailable: List<String>,
    val restore: List<Choice>,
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
    scalar(Choice.Field.WEB, overrides.web)
    scalar(Choice.Field.BUILT_IN, overrides.builtIn)
    scalar(Choice.Field.SEARCH_SERVICE, overrides.searchService)
    scalar(Choice.Field.TARGET, overrides.target)
    entries(overrides.local) { Choice.Local(it, null) }
    entries(overrides.servers) { Choice.Server(it, null) }
    entries(overrides.skills) { Choice.Skill(it, null) }
    entries(overrides.quickMessages) { Choice.Quick(it, null) }
}

internal fun Conversation.options(
    settings: Settings,
    canSwitch: Boolean,
    workspaceReady: Boolean,
    hostSupported: Boolean,
    phoneSupported: Boolean,
    skills: Set<String>,
): ConversationOptions {
    val chat = bindConfig(settings)
    val config = checkNotNull(chat.config)
    val role = settings.getAssistantById(assistantId)
    val target = settings.localTarget(chat, stream = false)
    val reasons = buildList {
        if (role == null) add("预设已删除，请重新选择")
        if (config.workspaceId != null && !workspaceReady) add("工作区不可用")
        if (config.acp != null) add("ACP 不使用本地模型与工具")
        else if (target == null) add("模型已移除或停用，请重新选择")
        else if (ModelAbility.TOOL !in target.model.abilities) add("当前模型不支持函数工具")
        if (config.workspaceHostAccess && !hostSupported) add("当前环境不支持宿主访问")
        if (LocalToolOption.PhoneUse in config.localTools && !phoneSupported) add("当前设备或渠道不支持手机操作")
        if (config.localTools.any { it is LocalToolOption.Subagents } && settings.childTarget(chat) == null) {
            add("委派目标不可用")
        }
        if (config.web && !config.builtIn && settings.searchServices.none { it.id == config.searchService }) {
            add("搜索服务已移除")
        }
        if (config.servers.any { id -> settings.mcpServers.none { it.id == id && it.commonOptions.enable } }) {
            add("部分 MCP 服务已删除或停用")
        }
        if (!skills.containsAll(config.skills)) add("部分技能不可用")
    }
    return ConversationOptions(config, canSwitch, role != null, reasons, config.restoreChoices())
}
