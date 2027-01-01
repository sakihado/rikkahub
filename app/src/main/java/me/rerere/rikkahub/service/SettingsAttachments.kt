package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.localFileUrls

internal fun Settings.referencedLocalFileUrls(): Set<String> = buildSet {
    fun addIfFileUrl(value: String?) {
        if (value?.startsWith("file://") == true) add(value)
    }
    addIfFileUrl((displaySetting.userAvatar as? Avatar.Image)?.url)
    addIfFileUrl(displaySetting.chatCustomFontPath)
    for (assistant in assistants) {
        addIfFileUrl((assistant.avatar as? Avatar.Image)?.url)
        addIfFileUrl(assistant.background)
        for (preset in assistant.presetMessages) {
            addAll(preset.parts.localFileUrls())
        }
    }
}
