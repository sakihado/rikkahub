package me.rerere.rikkahub

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.MODEL_SEARCH
import me.rerere.rikkahub.data.ai.resolveTools
import me.rerere.rikkahub.data.model.SearchMode
import org.junit.Assert.*
import org.junit.Test

class ToolResolutionTest {
    private val model = Model("wire", abilities = listOf(ModelAbility.TOOL), tools = setOf(BuiltInTools.UrlContext))
    private val base = Tool("session_state", "notes") { error("preview must not execute") }
    private val proxy = base.copy(name = MODEL_SEARCH)

    @Test fun `function capability is not demand and the proxy cannot justify itself`() {
        for (policy in GoogleToolPolicy.entries) {
            val target = LocalExecutionTarget(model, ProviderSetting.Google(normalTools = GoogleToolOptions(policy)), false)
            val direct = target.resolveTools(SearchMode.BUILT_IN, false, needsFunctions = false)
            assertTrue(BuiltInTools.Search in direct.builtIns && !direct.separate)
            direct.checkExecutors(emptyList())
            assertTrue(runCatching { direct.checkExecutors(listOf(proxy)) }.isFailure)
            val only = target.resolveTools(SearchMode.BUILT_IN, false, needsFunctions = true, searchOnly = true)
            assertEquals(setOf(BuiltInTools.Search), only.builtIns)
            assertFalse(only.functions)
            assertTrue(runCatching { only.checkExecutors(listOf(base)) }.isFailure)
            val normal = target.resolveTools(SearchMode.BUILT_IN, false, needsFunctions = true)
            assertTrue(normal.functions)
            assertEquals(policy == GoogleToolPolicy.NATIVE_MIXED, BuiltInTools.Search in normal.builtIns)
            assertEquals(policy == GoogleToolPolicy.MANUAL_EXCLUSIVE, normal.searchUnavailable != null)
            assertEquals(policy == GoogleToolPolicy.SEPARATE_REQUEST, normal.separate)
            if (normal.separate) {
                assertTrue(normal.builtIns.isEmpty())
                assertEquals(setOf(BuiltInTools.UrlContext), normal.suppressed)
                normal.checkExecutors(listOf(base, proxy))
                assertTrue(runCatching { normal.checkExecutors(listOf(proxy)) }.isFailure)
            } else normal.checkExecutors(listOf(base))
            for (mode in listOf(SearchMode.OFF, SearchMode.EXTERNAL)) {
                val other = target.resolveTools(mode, true, true)
                assertEquals(mode, other.search)
                assertFalse(other.separate || BuiltInTools.Search in other.builtIns)
                assertTrue(runCatching { target.resolveTools(mode, true, true, searchOnly = true) }.isFailure)
            }
        }
        val unsupported = LocalExecutionTarget(model, ProviderSetting.OpenAI(useResponseApi = false), false)
        assertNotNull(unsupported.resolveTools(SearchMode.BUILT_IN, true, false).searchUnavailable)
        assertTrue(runCatching { unsupported.resolveTools(SearchMode.BUILT_IN, true, true, true) }.isFailure)
    }
}
