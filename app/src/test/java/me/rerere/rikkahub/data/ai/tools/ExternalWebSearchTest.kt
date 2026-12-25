package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalWebSearchTest {
    @Test
    fun `parallel search is opt in per service for both search and scrape`() {
        fun policies(option: SearchServiceOptions) = createSearchTools(Settings(searchServices = listOf(option)))
            .associate { it.name to (it.isReadOnly && it.parallelRead?.invoke(JsonObject(emptyMap())) == true) }
        val tavily = policies(SearchServiceOptions.TavilyOptions())
        assertTrue(tavily.getValue("search_web"))
        assertTrue(tavily.getValue("scrape_web"))
        assertTrue(policies(SearchServiceOptions.BingLocalOptions()).getValue("search_web"))
        assertFalse(policies(SearchServiceOptions.ExaOptions()).getValue("search_web"))
    }

    @Test
    fun `external web search is disabled when conversation preference is disabled`() {
        val enabled = false
        val model = Model()

        assertFalse(ProviderCapabilities.resolve(null, model).needsExternalSearch(enabled))
    }

    @Test
    fun `external web search is enabled when conversation preference is enabled`() {
        val enabled = true
        val model = Model()

        assertTrue(ProviderCapabilities.resolve(null, model).needsExternalSearch(enabled))
    }

    @Test
    fun `built-in search suppresses enabled external web search`() {
        val enabled = true
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(ProviderCapabilities.resolve(null, model).needsExternalSearch(enabled))
    }

    @Test
    fun `built-in search remains exclusive when external web search is disabled`() {
        val enabled = false
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(ProviderCapabilities.resolve(null, model).needsExternalSearch(enabled))
    }

    @Test
    fun `unrelated built-in tools do not suppress external web search`() {
        val enabled = true
        val model = Model(tools = setOf(BuiltInTools.UrlContext))

        assertTrue(ProviderCapabilities.resolve(null, model).needsExternalSearch(enabled))
    }
}
