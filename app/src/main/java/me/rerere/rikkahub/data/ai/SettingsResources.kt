package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig

import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.service.targetFor
import me.rerere.rikkahub.service.resolve
import me.rerere.rikkahub.service.localTarget
import me.rerere.rikkahub.service.selectedSource
import me.rerere.rikkahub.service.localResources

internal fun Settings.targetFor(model: Model, stream: Boolean = false) =
    SettingsCatalog(this).targetFor(model, stream)

internal fun Settings.resolve(choice: ModelChoice?, stream: Boolean = false) =
    SettingsCatalog(this).resolve(choice, stream)

internal fun Settings.localTarget(
    conversation: Conversation,
    stream: Boolean = conversation.config?.role?.streamOutput == true,
) =
    SettingsCatalog(this).localTarget(conversation, stream)

internal fun Settings.selectedSource(chat: Conversation) =
    SettingsCatalog(this).selectedSource(chat)

internal fun Settings.localResources(
    chat: Conversation,
    choices: ConversationConfig? = chat.config,
    compression: Boolean = false,
    includeLegacyMemory: Boolean = true,
) =
    SettingsCatalog(this).localResources(chat, choices, compression, includeLegacyMemory)

internal fun Settings.retryPolicy() = if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE

/** Independent model tasks have no chat turn or preset. Only recheck the slot they selected. */
internal fun Settings.translationRequest(current: () -> LocalExecutionTarget?) = AuxiliaryRequest(
    resolve(ModelChoice(translateModeId)), translatePrompt, ReasoningLevel.fromBudgetTokens(translateThinkingBudget), current,
)
