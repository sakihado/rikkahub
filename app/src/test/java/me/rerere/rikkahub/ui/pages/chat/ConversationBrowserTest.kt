package me.rerere.rikkahub.ui.pages.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.paging.PagingData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationBrowserTest {
    @Test
    fun `rapid browsing changes only directory criteria not active draft or persisted defaults`() = runTest {
        var writes = 0
        val disk = object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                writes++
                return transform(emptyPreferences())
            }
        }
        val settings = SettingsStore(disk, backgroundScope)
        val defaults = settings.awaitLoaded()
        val active = Conversation.ofId(Uuid.random(), defaults.assistantId, newConversation = true)
        val store = FakeConversationStore()
        val session = ConversationSession(active.id, active, backgroundScope, store, {})
        session.initialize(load = { null }, create = { active })
        val browser = ConversationBrowser()
        val criteria = mutableListOf<ConversationFilter>()
        val visibleSettings = MutableStateFlow(defaults)
        backgroundScope.launch {
            browser.pages(visibleSettings, { filter, _ ->
                criteria += filter
                flowOf(PagingData.empty())
            }) { it.toString() }.collect {}
        }
        runCurrent()
        assertEquals(listOf(ConversationFilter()), criteria)
        // Even a change to the new-chat default from another client must not restart paging.
        visibleSettings.value = defaults.copy(assistantId = Uuid.random())
        runCurrent()
        assertEquals(1, criteria.size)
        val project = Project(name = "other")
        val preset = Uuid.random()
        repeat(100) {
            browser.select(ProjectScope.Unfiled)
            browser.selectPreset(preset)
            browser.select(ProjectScope.InProject(project.id))
            browser.reconcileProjects(listOf(project))
            assertEquals(ConversationFilter(ProjectScope.InProject(project.id), preset), browser.filter.value)
            runCurrent()
            assertEquals(browser.filter.value, criteria.last())
            browser.reconcileProjects(emptyList())
            assertEquals(ConversationFilter(assistantId = preset), browser.filter.value)
            browser.reconcilePresets(setOf(defaults.assistantId))
            assertEquals(ConversationFilter(), browser.filter.value)
            runCurrent()
            assertEquals(browser.filter.value, criteria.last())
        }
        assertEquals(201, criteria.size)
        assertSame(active, session.committed.value)
        assertSame(defaults, settings.settingsFlow.value)
        assertEquals(0, writes)
        assertEquals(0, store.writes.size)
    }
}
