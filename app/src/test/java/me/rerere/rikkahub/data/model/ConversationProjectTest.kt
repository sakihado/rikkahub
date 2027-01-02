package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.service.SettingsCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.androidPrompt
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.systemPromptSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ProjectDAO
import me.rerere.rikkahub.data.db.entity.ProjectEntity
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.HostAccess
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.preview
import me.rerere.rikkahub.service.withCustomPrompt
import me.rerere.rikkahub.service.withSupplementalPrompt
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationProjectTest {
    private val model = Model("model")
    private val last = Assistant(name = "Last", workspaceId = Uuid.random(), systemPrompt = "last-base")
    private val preset = Assistant(
        name = "Preset", reasoningLevel = ReasoningLevel.HIGH, workspaceId = Uuid.random(), systemPrompt = "base",
        presetMessages = listOf(UIMessage.user("starter")), enabledSkills = setOf("render"),
    )
    private val settings = Settings(
        assistantId = last.id,
        chatModelId = model.id,
        assistants = listOf(last, preset),
        providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
    )

    @Test
    fun `folder with legacy defaults only sets placement and rename preserves stored legacy columns`() = runBlocking {
        val dao = InMemoryProjectDAO()
        val repo = ProjectRepository(dao)
        val folderId = Uuid.random()
        val legacyWorkspace = Uuid.random()
        dao.insert(
            ProjectEntity(
                id = folderId.toString(),
                name = "legacy-space",
                sortIndex = 2,
                createAt = 100L,
                workspaceId = legacyWorkspace.toString(),
                defaultAssistantId = preset.id.toString(),
                systemPrompt = "legacy-folder-rule",
            )
        )

        val folder = checkNotNull(repo.getById(folderId))
        val implicit = settings.newConversation(Uuid.random(), null, folder)
        assertEquals(folder.id, implicit.folderId)
        assertEquals(last.id, implicit.assistantId)
        assertEquals(last.workspaceId, implicit.config?.workspaceId)
        assertNull(implicit.config?.projectPrompt)
        assertFalse(implicit.workspaceHostAccess)
        assertNull(implicit.workspaceCwd)

        val explicit = settings.newConversation(Uuid.random(), preset.id, folder)
        assertEquals(folder.id, explicit.folderId)
        assertEquals(preset.id, explicit.assistantId)
        val starter = explicit.currentMessages.single()
        val template = preset.presetMessages.single()
        assertEquals(template.role, starter.role)
        assertEquals(template.parts, starter.parts)
        assertFalse(template.id == starter.id)
        assertEquals(starter.id, explicit.messageNodes.single().candidates!!.single().authored?.id)
        assertEquals(preset.workspaceId, explicit.config?.workspaceId)
        assertEquals(ReasoningLevel.HIGH, explicit.config?.reasoningLevel)
        assertEquals(preset.enabledSkills, explicit.config?.enabledSkills)
        assertNull(explicit.config?.projectPrompt)

        val stalePreset = settings.newConversation(Uuid.random(), Uuid.random(), folder)
        assertEquals(folder.id, stalePreset.folderId)
        assertEquals(last.id, stalePreset.assistantId)
        assertEquals(last.workspaceId, stalePreset.config?.workspaceId)
        assertNull(stalePreset.config?.projectPrompt)

        val unfiled = settings.newConversation(Uuid.random(), null, null)
        assertNull(unfiled.folderId)
        assertEquals(last.id, unfiled.assistantId)
        assertEquals(last.workspaceId, unfiled.config?.workspaceId)
        assertNull(unfiled.config?.projectPrompt)
        assertEquals(last.id, settings.assistantId)

        assertTrue(repo.rename(folderId, "  renamed-folder  "))
        assertEquals("renamed-folder", repo.getById(folderId)?.name)
        val raw = checkNotNull(dao.getById(folderId.toString()))
        assertEquals("renamed-folder", raw.name)
        assertEquals(legacyWorkspace.toString(), raw.workspaceId)
        assertEquals(preset.id.toString(), raw.defaultAssistantId)
        assertEquals("legacy-folder-rule", raw.systemPrompt)
    }

    @Test
    fun `retained workspace and supplemental instructions survive folder changes and can be edited or cleared`() {
        val folderA = Project(name = "folder-a")
        val folderB = Project(name = "folder-b")
        val retainedWorkspace = Uuid.random()
        val base = settings.newConversation(Uuid.random(), preset.id, folderA)
        val legacy = base.copy(
            config = checkNotNull(base.config).copy(
                workspaceId = retainedWorkspace,
                projectPrompt = "retained-rule {{char}}",
            ),
            messageNodes = listOf(UIMessage.user("hello").toMessageNode()),
        ).choose(SettingsCatalog(settings), Choice.Shield(HostAccess.PROBE, retainedWorkspace))

        val config = checkNotNull(legacy.config)
        assertEquals(config, JsonInstant.decodeFromString<ConversationConfig>(JsonInstant.encodeToString(config)))
        assertFalse(JsonInstant.encodeToString(legacy.toDto()).contains("retained-rule"))
        assertEquals("base\n\nretained-rule Preset", LocalTurnScope(settings.localResources(legacy), legacy).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) })

        // Moving to another folder or removing from folder preserves workspace, instructions, and host grants.
        val moved = legacy.copy(folderId = folderB.id).bindConfig(settings)
        val unfiled = moved.copy(folderId = null).bindConfig(settings)
        for (chat in listOf(moved, unfiled)) {
            assertEquals(retainedWorkspace, chat.config?.workspaceId)
            assertEquals("retained-rule {{char}}", chat.config?.projectPrompt)
            assertTrue(chat.workspaceHostAccess)
            assertEquals(preset.id, chat.dataScopeId)
        }
        assertEquals(config.projectPrompt, unfiled.choose(SettingsCatalog(settings), ConversationAction.Search(true, null)).config?.projectPrompt)

        // Fork stays in the original folder by default, preserves workspace/instructions, and drops privileges.
        val fork = checkNotNull(moved.fork(moved.currentMessages.single().id, emptySet()) { it })
        assertEquals(folderB.id, fork.folderId)
        assertEquals(retainedWorkspace, fork.config?.workspaceId)
        assertEquals("retained-rule {{char}}", fork.config?.projectPrompt)
        assertFalse(fork.workspaceHostAccess)

        // Supplemental instructions belong to the conversation: editable and clearable even without folder or preset.
        val presetDeleted = settings.copy(assistants = listOf(last))
        val preview = unfiled.preview(SettingsCatalog(settings), last.id)
        val edited = unfiled.withSupplementalPrompt(SettingsCatalog(presetDeleted), "updated-rule {{char}}")
        assertTrue(runCatching { preview.commit(SettingsCatalog(settings), edited) }.isFailure)
        assertEquals("updated-rule {{char}}", edited.config?.projectPrompt)
        assertEquals(retainedWorkspace, edited.config?.workspaceId)
        assertTrue(edited.workspaceHostAccess)
        assertFalse(JsonInstant.encodeToString(edited.toDto()).contains("updated-rule"))
        assertEquals(
            "base\n\nupdated-rule Preset",
            LocalTurnScope(presetDeleted.localResources(edited), edited).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) },
        )

        val withCustom = edited.withCustomPrompt(SettingsCatalog(presetDeleted), "custom-prompt")
        assertEquals("updated-rule {{char}}", withCustom.config?.projectPrompt)
        assertEquals(
            "custom-prompt\n\nupdated-rule Preset",
            LocalTurnScope(presetDeleted.localResources(withCustom), withCustom).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) },
        )

        val cleared = withCustom.withSupplementalPrompt(SettingsCatalog(presetDeleted), null)
        assertNull(cleared.config?.projectPrompt)
        assertEquals("custom-prompt", cleared.activeCustomSystemPrompt)
        assertEquals(
            "custom-prompt",
            LocalTurnScope(presetDeleted.localResources(cleared), cleared).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) },
        )
        assertNull(withCustom.withSupplementalPrompt(SettingsCatalog(presetDeleted), "   ").config?.projectPrompt)
        assertEquals("base", checkNotNull(cleared.config?.role).systemPromptSource(null, cleared.config?.projectPrompt))
    }

    private class InMemoryProjectDAO : ProjectDAO {
        private val rows = MutableStateFlow(emptyList<ProjectEntity>())
        override fun observeAll() = rows
        override suspend fun getById(id: String) = rows.value.find { it.id == id }
        override suspend fun insert(project: ProjectEntity) { rows.value += project }
        override suspend fun rename(id: String, name: String): Int {
            var updated = 0
            rows.value = rows.value.map {
                if (it.id == id) {
                    updated++
                    it.copy(name = name)
                } else it
            }
            return updated
        }
        override suspend fun unfileConversations(id: String) = Unit
        override suspend fun deleteById(id: String) { rows.value = rows.value.filterNot { it.id == id } }
    }
}
