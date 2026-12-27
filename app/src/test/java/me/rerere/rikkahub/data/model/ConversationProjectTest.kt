package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.HostAccess
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.systemPromptSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationProjectTest {
    private val last = Assistant(workspaceId = Uuid.random())
    private val preset = Assistant(
        reasoningLevel = ReasoningLevel.HIGH, workspaceId = Uuid.random(), systemPrompt = "base",
        presetMessages = listOf(UIMessage.user("starter")), enabledSkills = setOf("render"),
    )
    private val settings = Settings(assistantId = last.id, assistants = listOf(last, preset))
    private val project = Project(
        name = "shared", workspaceId = Uuid.random(), defaultAssistantId = preset.id, systemPrompt = "private-extra",
    )

    @Test
    fun `project snapshot combines environment and preset without granting host access or overwriting either`() {
        val chat = settings.newConversation(Uuid.random(), null, project)
        assertEquals(project.id, chat.folderId)
        assertEquals(preset.id, chat.assistantId)
        assertEquals(preset.presetMessages, chat.currentMessages)
        val config = checkNotNull(chat.config)
        assertEquals(project.workspaceId, config.workspaceId)
        assertEquals(ReasoningLevel.HIGH, config.reasoningLevel)
        assertEquals(preset.enabledSkills, config.enabledSkills)
        assertFalse(config.workspaceHostAccess)
        assertNull(chat.workspaceCwd)
        assertEquals("base\n\nprivate-extra", checkNotNull(config.role).systemPromptSource(chat.activeCustomSystemPrompt, config.projectPrompt))
        assertEquals("custom\n\nprivate-extra", checkNotNull(config.role).systemPromptSource("custom", config.projectPrompt))
        assertEquals(config, JsonInstant.decodeFromString<ConversationConfig>(JsonInstant.encodeToString(config)))
        assertFalse(JsonInstant.encodeToString(chat.toDto()).contains("private-extra"))
        val edited = chat.choose(settings, ConversationAction.Search(true, null))
        assertEquals(config.projectPrompt, edited.config?.projectPrompt)
        assertEquals(config, chat.copy(folderId = null).bindConfig(settings).config)
        assertEquals(last.id, settings.assistantId)
    }

    @Test
    fun `explicit preset wins then project default then last used and ordinary drafts are bound too`() {
        val explicit = settings.newConversation(Uuid.random(), last.id, project)
        assertEquals(last.id, explicit.assistantId)
        assertEquals(project.workspaceId, explicit.config?.workspaceId)
        val stale = project.copy(defaultAssistantId = Uuid.random(), workspaceId = null)
        assertEquals(last.workspaceId, settings.newConversation(Uuid.random(), null, stale).config?.workspaceId)
        val fallback = settings.newConversation(Uuid.random(), Uuid.random(), project.copy(workspaceId = null))
        assertEquals(preset.workspaceId, fallback.config?.workspaceId)
        val plain = settings.newConversation(Uuid.random(), null, null)
        assertNull(plain.folderId)
        assertEquals(last.workspaceId, plain.config!!.workspaceId)
    }
}
