package me.rerere.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderCapabilitiesTest {
    private val model = Model(modelId = "gemini-4-neon", tools = setOf(BuiltInTools.Search))

    @Test
    fun `PDF routing, search conflicts and thought replay are one immutable decision`() {
        val provider = ProviderSetting.Google(
            visualBookMode = GoogleVisualBookMode.VECTOR_PDF,
            builtInToolCompatMode = GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS,
            crossChannelThoughtPolicy = GoogleCrossChannelThoughtPolicy.STRIP_SIGNATURE_KEEP_THOUGHT_TEXT,
            useNativeFileUpload = true,
        )
        val local = ProviderCapabilities.resolve(provider, model)
        assertEquals(ProviderCapabilities.Pdf.NATIVE, local.pdf)
        assertEquals(ProviderCapabilities.BookLayout.GOOGLE_VECTOR, local.book?.layout)
        assertFalse(local.needsExternalSearch(true))
        assertTrue(local.needsExternalSearch(true, functionTools = true))
        assertFalse(local.needsExternalSearch(false, functionTools = true))
        assertEquals(provider.crossChannelThoughtPolicy, local.thoughtPolicy)
        val vertex = ProviderCapabilities.resolve(provider.copy(vertexAI = true), model)
        assertEquals(ProviderCapabilities.Pdf.TEXT, vertex.pdf)
        assertNull(vertex.book)
        val inline = ProviderCapabilities.resolve(provider.copy(useNativeFileUpload = false, useInlineFileUpload = true), model)
        assertEquals(ProviderCapabilities.Pdf.INLINE, inline.pdf)
        assertEquals(local.book, inline.book)
    }

    @Test
    fun `effective protocol is shared by provider settings and static capabilities`() {
        val chat = ProviderSetting.OpenAI(useResponseApi = false)
        val responses = chat.copy(useResponseApi = true)
        val generate = ProviderSetting.Google(useInteractionsApi = false)
        val interactions = generate.copy(useInteractionsApi = true)
        val vertexFallback = interactions.copy(vertexAI = true, useServiceAccount = false, location = "global")

        assertEquals(ProviderProtocol.OPENAI_CHAT_COMPLETIONS, chat.requestProtocol())
        assertEquals(chat.requestProtocol(), ProviderCapabilities.resolve(chat, model).protocol)
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, responses.requestProtocol())
        assertEquals(responses.requestProtocol(), ProviderCapabilities.resolve(responses, model).protocol)
        assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, generate.requestProtocol())
        assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, interactions.requestProtocol())
        assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, vertexFallback.requestProtocol())
        assertEquals(ProviderProtocol.CLAUDE_MESSAGES, ProviderSetting.Claude().requestProtocol())
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, ProviderSetting.ChatGPT().requestProtocol())
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, ProviderSetting.Grok().requestProtocol())
    }

    @Test
    fun `Chat and Responses share handoff rules without sharing visual layout`() {
        val chat = ProviderSetting.OpenAI(visualBookMode = VisualBookMode.IMAGE, useResponseApi = false)
        val first = ProviderCapabilities.resolve(chat, model)
        val second = ProviderCapabilities.resolve(chat.copy(useResponseApi = true), model)
        assertTrue(first.openAiHandoff && second.openAiHandoff)
        assertEquals("high", first.book?.detail)
        assertEquals("original", second.book?.detail)
        assertFalse(ProviderCapabilities.resolve(ProviderSetting.Claude(), model).openAiHandoff)
    }
}
