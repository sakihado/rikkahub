package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig

import me.rerere.rikkahub.service.requireChatTarget
import me.rerere.rikkahub.service.dataAccess
import me.rerere.rikkahub.service.liveTurn
import me.rerere.rikkahub.service.localOptions
import me.rerere.rikkahub.service.chatInputs
import me.rerere.rikkahub.service.compressionInputs
import me.rerere.rikkahub.service.SettingsCatalog

internal fun Settings.requireChatTarget(chat: Conversation) =
    SettingsCatalog(this).requireChatTarget(chat)

internal fun Settings.dataAccess(chat: Conversation, includeLegacyMemory: Boolean = true) =
    SettingsCatalog(this).dataAccess(chat, includeLegacyMemory)

internal fun Settings.liveTurn(chat: Conversation, choices: ConversationConfig, compression: Boolean = false) =
    SettingsCatalog(this).liveTurn(chat, choices, compression)

internal fun Settings.localOptions(chat: Conversation) =
    SettingsCatalog(this).localOptions(chat)

internal fun Settings.chatInputs(chat: Conversation) =
    SettingsCatalog(this).chatInputs(chat)

internal fun Settings.compressionInputs(chat: Conversation) =
    SettingsCatalog(this).compressionInputs(chat)
