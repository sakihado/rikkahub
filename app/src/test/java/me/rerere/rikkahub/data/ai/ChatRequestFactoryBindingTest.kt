package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.withRetry
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.choose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.ZERO
import kotlin.uuid.Uuid

class ChatRequestFactoryBindingTest {
    @Test
    fun `idle compression compares detached models and the selected search mode separately`() {
        val model = Model(modelId = "search-model", tools = setOf(BuiltInTools.Search))
        val assistant = Assistant(chatModelId = model.id, enableWebSearch = true)
        val settings = Settings(
            assistantId = assistant.id,
            assistants = listOf(assistant),
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
        )
        val source = settings.newConversation(Uuid.random(), assistant.id, null)
            .choose(settings, ConversationAction.Search(web = true, builtIn = false))
        val target = settings.requireChatTarget(source)
        val scope = LocalTurnScope(settings, source)

        assertTrue(BuiltInTools.Search in model.tools)
        assertFalse(BuiltInTools.Search in target.model.tools)
        assertTrue(compressionBindingCurrent(scope, source, settings, source, target.model))
        val changed = source.choose(settings, ConversationAction.Search(web = false, builtIn = true))
        assertFalse(compressionBindingCurrent(scope, source, settings, changed, target.model))
    }

    @Test
    fun `compression retry stops after the session switches models while ordinary turn binding stays captured`() =
        runTest {
        val modelA = Model(modelId = "model-a")
        val modelB = Model(modelId = "model-b")
        val assistant = Assistant(chatModelId = modelA.id)
        val settings = Settings(
            assistantId = assistant.id,
            assistants = listOf(assistant),
            providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA, modelB))),
        )
        val source = settings.newConversation(Uuid.random(), assistant.id, null)
        val scope = LocalTurnScope(settings, source)
        val target = settings.requireChatTarget(source)
        val switched = source.choose(settings, ConversationAction.Configure(modelB.id))

        assertTrue(scope.requestCurrent(settings, switched))
        assertFalse(compressionBindingCurrent(scope, source, settings, switched, target.model))

        var live = source
        var dispatched = 0
        val failure = runCatching {
            withRetry(RetryPolicy(maxRetries = 1, initialDelay = ZERO)) {
                check(compressionBindingCurrent(scope, source, settings, live, target.model)) {
                    "Compression authorization changed"
                }
                // This stands for the first request reaching the provider and failing on the network.
                dispatched++
                live = switched
                throw IOException("synthetic network disconnect")
            }
        }.exceptionOrNull()

        assertEquals("Compression authorization changed", failure?.message)
        assertEquals(1, dispatched)
    }
}
