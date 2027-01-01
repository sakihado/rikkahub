package me.rerere.ai.provider

import me.rerere.rikkahub.utils.JsonInstant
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
        assertTrue(local.supportsBuiltInSearch)
        assertTrue(local.allowsBuiltInTools(functionTools = false))
        assertFalse(local.allowsBuiltInTools(functionTools = true))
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
    fun `old Google settings round trip without changing the selected connection`() {
        for (mode in listOf("standard", "snake_case", "prefer_function_tools")) {
            val raw = """{"type":"google","builtInToolCompatMode":"$mode"}"""
            val saved = JsonInstant.decodeFromString<ProviderSetting>(raw) as ProviderSetting.Google
            val normal = ProviderCapabilities.resolve(saved, model)
            assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, normal.protocol)
            assertEquals(mode != "prefer_function_tools", normal.allowsBuiltInTools(true))
            assertEquals(mode == "snake_case", normal.google?.toolConfigEncoding == GoogleToolEncoding.SNAKE_CASE)
            val encoded = JsonInstant.encodeToString(saved)
            assertFalse(listOf("normalTools", "antigravityTools", "dshTools").any { it in encoded })
            val owner = saved.copy(useInteractionsApi = true)
            for (profile in listOf(ClientCompatProfile.ANTIGRAVITY, ClientCompatProfile.DSH)) {
                val connection = owner.copy(clientCompat = profile)
                val directory = owner.addModel(model.copy(providerOverwrite = connection))
                val reopened = JsonInstant.decodeFromString<ProviderSetting>(JsonInstant.encodeToString(directory))
                assertEquals(directory, reopened)
                val entry = reopened.models.single()
                val actual = entry.providerOverwrite as ProviderSetting.Google
                assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, reopened.requestProtocol())
                assertEquals(profile, actual.effectiveClientCompat)
                assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, actual.requestProtocol())
                assertFalse(ProviderCapabilities.resolve(actual, entry).allowsBuiltInTools(true))
                val vertex = actual.copy(vertexAI = true, useServiceAccount = true, location = "global")
                assertEquals(ClientCompatProfile.NONE, vertex.effectiveClientCompat)
                assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, vertex.requestProtocol())
                assertTrue(ProviderCapabilities.resolve(vertex, entry).allowsBuiltInTools(true))
                assertEquals(owner, actual.copy(clientCompat = null))
            }
        }
    }

    @Test
    fun `legacy Google boolean supplies the missing client profile`() {
        val raw = """{"gatewayCompatibility":true,"useInteractionsApi":true}"""
        val saved = JsonInstant.decodeFromString<ProviderSetting.Google>(raw)
        assertEquals(ClientCompatProfile.ANTIGRAVITY, saved.effectiveClientCompat)
        assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, saved.requestProtocol())
        assertFalse(ProviderCapabilities.resolve(saved, model).allowsBuiltInTools(true))
        assertEquals(saved, JsonInstant.decodeFromString<ProviderSetting.Google>(JsonInstant.encodeToString(saved)))
        val off = saved.copy(clientCompat = ClientCompatProfile.NONE)
        assertEquals(ClientCompatProfile.NONE, off.effectiveClientCompat)
        assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, off.requestProtocol())
        assertTrue(ProviderCapabilities.resolve(off, model).allowsBuiltInTools(true))
    }

    @Test
    fun `ordinary and simulated choices stay independent through switches and reopen`() {
        val ordinary = GoogleToolOptions(GoogleToolPolicy.SEPARATE_REQUEST, GoogleToolEncoding.SNAKE_CASE)
        val mixed = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED)
        val saved = ProviderSetting.Google(useInteractionsApi = true, normalTools = ordinary)
        val anti = saved.copy(clientCompat = ClientCompatProfile.ANTIGRAVITY, antigravityTools = mixed)
        val dsh = anti.copy(clientCompat = ClientCompatProfile.DSH)
        val reopened = JsonInstant.decodeFromString<ProviderSetting.Google>(JsonInstant.encodeToString(dsh))
        val off = reopened.copy(clientCompat = ClientCompatProfile.NONE)
        assertEquals(dsh, reopened)
        assertNull(reopened.dshTools)
        for (connection in listOf(saved, off)) {
            assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, connection.requestProtocol())
            assertEquals(ordinary, connection.compatibility.options)
            assertFalse(connection.compatibility.allowsMixedTools)
            assertNull(connection.compatibility.toolConfigEncoding)
        }
        for (connection in listOf(anti, reopened.copy(clientCompat = ClientCompatProfile.ANTIGRAVITY))) {
            val active = checkNotNull(ProviderCapabilities.resolve(connection, model).google)
            assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, active.protocol)
            assertEquals(mixed, active.options)
            assertEquals(GoogleToolEncoding.STANDARD, active.toolConfigEncoding)
            assertTrue(active.allowsNativeServerHistory)
        }
        assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, reopened.requestProtocol())
        assertEquals(GoogleToolPolicy.MANUAL_EXCLUSIVE, reopened.compatibility.options.policy)
        assertFalse(reopened.compatibility.allowsNativeServerHistory)
        val manual = reopened.copy(dshTools = GoogleToolOptions(GoogleToolPolicy.MANUAL_EXCLUSIVE))
        val stored = JsonInstant.encodeToString(manual)
        assertEquals(manual, JsonInstant.decodeFromString<ProviderSetting.Google>(stored))
        assertEquals(reopened.compatibility.options, manual.compatibility.options)
        val explicit = reopened.copy(dshTools = mixed.copy(encoding = GoogleToolEncoding.SNAKE_CASE))
        assertEquals(GoogleToolEncoding.SNAKE_CASE, explicit.compatibility.toolConfigEncoding)
        assertEquals(ordinary, explicit.copy(vertexAI = true).compatibility.options)
        assertEquals(saved.copy(antigravityTools = mixed), off.copy(clientCompat = null))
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
