package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleCompatibility
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ThoughtReplayContext
import me.rerere.ai.util.json
import me.rerere.ai.util.removeElements

// Both spellings are in use on Google endpoints and proxies. Custom options must not
// replace the selected tools, history or system instruction, or enable remote state.
private val googleEnvelope = setOf(
    "toolconfig", "tool_config", "systeminstruction", "system_instruction", "previousinteractionid", "previousresponseid",
)
private val googleNoCache = googleEnvelope + setOf("cachedcontent", "cached_content")
private val googleInteractionsReserved = googleNoCache + "store"

internal val GoogleCompatibility.googleReservedFields: Set<String>
    get() = when {
        protocol == ProviderProtocol.GOOGLE_INTERACTIONS -> googleInteractionsReserved
        allowsCachedContent -> googleEnvelope
        else -> googleNoCache
    }

/** Resolve from the original route, not the single API key selected for file uploads. */
internal class GoogleRequestOptions(setting: ProviderSetting.Google, val params: TextGenerationParams) {
    private val compatibility = setting.compatibility
    val tools = compatibility.toolFields(params)
    val reserved = compatibility.googleReservedFields
    val thoughts = ThoughtReplayContext(setting.thoughtSignatureOrigin(), setting.crossChannelThoughtPolicy)
}

private val unsupportedSchemaFields = listOf(
    "const", "exclusiveMaximum", "exclusiveMinimum", "format", "additionalProperties", "propertyNames", "enum",
)

/** The same small fragment is used for measurement and both send paths. Validate before
 * resolving files: an invalid combination must not even start an attachment upload. */
internal fun GoogleCompatibility.toolFields(params: TextGenerationParams): JsonObject = buildJsonObject {
    validateTools(params)
    val functions = params.tools
    val builtIns = params.builtInTools
    if (functions.isEmpty() && builtIns.isEmpty()) return@buildJsonObject
    val interactions = protocol == ProviderProtocol.GOOGLE_INTERACTIONS
    fun declaration(tool: Tool) = buildJsonObject {
        if (interactions) put("type", "function")
        put("name", tool.name)
        put("description", tool.description)
        val schema = json.encodeToJsonElement(tool.parameters())
        put("parameters", if (interactions) schema else schema.removeElements(unsupportedSchemaFields))
    }
    putJsonArray("tools") {
        if (interactions) {
            functions.forEach { add(declaration(it)) }
        } else if (functions.isNotEmpty()) {
            add(buildJsonObject {
                putJsonArray("functionDeclarations") { functions.forEach { add(declaration(it)) } }
            })
        }
        for (tool in builtIns) {
            val name = when (tool) {
                BuiltInTools.Search -> if (interactions) "google_search" else "googleSearch"
                BuiltInTools.UrlContext -> if (interactions) "url_context" else "urlContext"
                BuiltInTools.ImageGeneration -> error("Unsupported Google built-in tool")
            }
            add(buildJsonObject {
                if (interactions) put("type", name) else put(name, buildJsonObject {})
            })
        }
    }
    if (functions.isNotEmpty() && builtIns.isNotEmpty()) {
        when (toolConfigEncoding) {
            GoogleToolEncoding.STANDARD -> put("toolConfig", buildJsonObject {
                put("includeServerSideToolInvocations", true)
            })
            GoogleToolEncoding.SNAKE_CASE -> put("tool_config", buildJsonObject {
                put("include_server_side_tool_invocations", true)
            })
            null -> Unit
        }
    }
}
