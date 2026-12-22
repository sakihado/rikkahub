package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.search.SearchServiceOptions
import kotlin.uuid.Uuid

/** Only this fixed vocabulary may reach startup UI. Never include parser exceptions or values. */
internal class UnsafeServiceList(val reason: String) : IllegalArgumentException(reason)

/** Only staged imports need a separate rescue copy. Live settings already have byte snapshots. */
@Serializable
internal class IsolatedServices(
    val searchServices: Map<Int, JsonElement>,
    val mcpServers: Map<Int, JsonElement>,
    val assistants: Map<Int, JsonElement> = emptyMap(),
    val providers: Map<Int, JsonElement> = emptyMap(),
) {
    fun originalEntries(source: JsonObject) = IsolatedServices(
        searchServices.mapValues { (index, _) -> source.getValue("searchServices").jsonArray[index] },
        mcpServers.mapValues { (index, _) -> source.getValue("mcpServers").jsonArray[index] },
        assistants.mapValues { (index, _) -> source.getValue("assistants").jsonArray[index] },
        providers.mapValues { (index, _) -> source.getValue("providers").jsonArray[index] },
    )

    fun notice(): String {
        val summary = listOfNotNull(
            if (searchServices.isNotEmpty()) "搜索 ${searchServices.size} 项" else null,
            if (mcpServers.isNotEmpty()) "MCP ${mcpServers.size} 项" else null,
            if (assistants.isNotEmpty()) "助手 ${assistants.size} 项" else null,
            if (providers.isNotEmpty()) "服务商 ${providers.size} 项" else null,
        ).joinToString("、")
        return "已隔离损坏配置：$summary"
    }
}

/** One reader per settings document. Keep original positions until the selection is known. */
internal class SettingsServiceLists(private val json: Json) {
    private companion object {
        val assistantFields = Assistant.serializer().descriptor.elementNames.toSet()
    }

    private val badSearch = mutableMapOf<Int, JsonElement>()
    private val badMcp = mutableMapOf<Int, JsonElement>()
    private val badAssistants = mutableMapOf<Int, JsonElement>()
    private val badProviders = mutableMapOf<Int, JsonElement>()

    fun assistants(input: JsonElement): List<Assistant> =
        read(input, "助手", badAssistants) { entry ->
            // Every Assistant field has a default. An unrelated object would otherwise get a new ID and tools.
            require(entry is JsonObject && entry.keys.any { it in assistantFields })
            json.decodeFromJsonElement<Assistant>(entry)
        }

    fun providers(input: JsonElement): List<ProviderSetting> =
        read(input, "服务商", badProviders) { json.decodeFromJsonElement<ProviderSetting>(it) }

    fun search(input: JsonElement): List<SearchServiceOptions> =
        read(input, "搜索", badSearch) { json.decodeFromJsonElement<SearchServiceOptions>(it) }

    fun mcp(input: JsonElement): List<McpServerConfig> {
        val servers = read(input, "MCP", badMcp) { json.decodeFromJsonElement<McpServerConfig>(it) }
        if (badMcp.isNotEmpty()) {
            // A grant to a damaged server must not activate a different server with the same UUID.
            val ids = servers.mapTo(hashSetOf()) { it.id }
            for (entry in badMcp.values) {
                val item = entry as? JsonObject ?: continue
                val id = (item["id"] as? JsonPrimitive)?.content ?: continue
                if (Uuid.parseOrNull(id) in ids) throw UnsafeServiceList("MCP 配置标识冲突")
            }
        }
        return servers
    }

    private inline fun <T : Any> read(
        input: JsonElement,
        name: String,
        rejected: MutableMap<Int, JsonElement>,
        decode: (JsonElement) -> T,
    ): List<T> {
        if (input !is JsonArray) throw UnsafeServiceList("$name 配置不是列表")
        val valid = input.mapIndexedNotNull { index, entry ->
            try {
                decode(entry)
            } catch (_: IllegalArgumentException) {
                // SerializationException and malformed UUIDs, not CancellationException or I/O.
                rejected[index] = entry
                null
            }
        }
        if (valid.isEmpty() && rejected.isNotEmpty()) {
            throw UnsafeServiceList("$name 配置全部损坏（${rejected.size} 项）")
        }
        return valid
    }

    fun finish(
        settings: Settings,
        references: ConversationReferences,
        onIsolation: (IsolatedServices) -> Unit,
    ): Settings {
        if (badSearch.isEmpty() && badMcp.isEmpty() && badAssistants.isEmpty() && badProviders.isEmpty()) return settings
        val selected = settings.searchServiceSelected
        val originalSize = settings.searchServices.size + badSearch.size
        if (badSearch.isNotEmpty() && (selected !in 0 until originalSize || selected in badSearch)) {
            // Clamping or clearing would send queries to another service (including the default).
            throw UnsafeServiceList("无法确认选中的搜索服务（损坏 ${badSearch.size} 项）")
        }
        val isolated = IsolatedServices(badSearch, badMcp, badAssistants, badProviders)
        isolated.checkBindings(settings, references)
        onIsolation(isolated)
        return settings.copy(searchServiceSelected = selected - badSearch.keys.count { it < selected })
    }
}
