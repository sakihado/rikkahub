package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.datastore.Settings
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
}
