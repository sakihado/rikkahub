package me.rerere.rikkahub

import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.LocalTurnBinding
import me.rerere.rikkahub.data.ai.modelChoice
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationRole
import me.rerere.rikkahub.data.model.PresetDefaults
import org.junit.Assert.*
import org.junit.Test

class LocalTurnBindingTest {
    @Test fun `one selection one route separate data permissions`() {
        val provider = ProviderSetting.Claude()
        val model = Model("a", providerOverwrite = provider)
        val target = LocalExecutionTarget(model, provider, false)
        val config = ConversationConfig(chatModelId = model.id, initialProviderId = provider.id,
            defaults = PresetDefaults(emptyList()), role = ConversationRole("frozen", "p", .7f, null, 128, false, false, 0))
        val chat = Conversation.ofId(Uuid.random()).copy(config = config)
        val grants = DataAccess("memory", chat.assistantId)
        val turn = LocalTurnBinding(chat, target, grants)
        val next = chat.copy(config = config.copy(chatModelId = Uuid.random()))
        assertTrue(turn.current(next, target, grants))
        assertFalse(turn.current(next, target, grants.copy(historyScope = null)))
        assertFalse(turn.current(next, target, grants.copy(memoryId = null)))
        assertFalse(config.modelChoice!!.accepts(model, Uuid.random()))
        assertEquals(.7f, turn.params().temperature)
        assertNull(turn.params().model.providerOverwrite)
        assertEquals(model.id, turn.params().model.id)
    }
}
