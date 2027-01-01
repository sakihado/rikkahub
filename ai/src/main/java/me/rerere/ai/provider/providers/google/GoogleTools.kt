package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.GoogleCompatibility
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ThoughtReplayContext
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.removeElements

// The tool fragment owns both aliases, including custom restrictions. Never merge or
// charge them a second time as generic generation overrides.
private val toolConfigKeys = setOf("toolconfig", "tool_config")
private val invocationFlags = setOf("includeserversidetoolinvocations", "include_server_side_tool_invocations")
private val callingKeys = setOf("functionCallingConfig", "function_calling_config")
private val googleEnvelope = toolConfigKeys + setOf(
    "systeminstruction", "system_instruction", "previousinteractionid", "previousresponseid",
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
    val interactions = protocol == ProviderProtocol.GOOGLE_INTERACTIONS
    fun declaration(tool: Tool) = buildJsonObject {
        if (interactions) put("type", "function")
        put("name", tool.name)
        put("description", tool.description)
        val schema = json.encodeToJsonElement(tool.parameters())
        put("parameters", if (interactions) schema else schema.removeElements(unsupportedSchemaFields))
    }
    if (functions.isNotEmpty() || builtIns.isNotEmpty()) putJsonArray("tools") {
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
    val mixed = functions.isNotEmpty() && builtIns.isNotEmpty()
    putToolConfig(params.customBody, toolConfigEncoding.takeIf { mixed }, interactions)
}

/** Only the opt-in belongs to the encoder. Keep the first user spelling when no opt-in
 * is needed, and recursively merge both aliases into a single object, never a scalar. */
private fun JsonObjectBuilder.putToolConfig(
    customBody: List<CustomBody>,
    encoding: GoogleToolEncoding?,
    interactions: Boolean,
) {
    var customKey: String? = null
    val fields = mutableListOf<CustomBody>()
    for ((key, value) in customBody) {
        if (key.lowercase() !in toolConfigKeys || value !is JsonObject) continue
        for ((name, field) in value) {
            if (name.lowercase() in invocationFlags) continue
            if (customKey == null) customKey = if ('_' in key) "tool_config" else "toolConfig"
            fields += CustomBody(name, field)
        }
    }
    val (key, flag) = when (encoding) {
        GoogleToolEncoding.STANDARD -> "toolConfig" to "includeServerSideToolInvocations"
        GoogleToolEncoding.SNAKE_CASE -> "tool_config" to "include_server_side_tool_invocations"
        null -> (customKey ?: return) to null
    }
    val (restrictions, other) = fields.partition { it.key in callingKeys }
    if (interactions) {
        require(restrictions.isEmpty()) { "Interactions cannot apply generateContent function calling restrictions" }
        return
    }
    val base = buildJsonObject {
        if (flag != null) put(flag, true)
        if (restrictions.isNotEmpty()) put(restrictions.first().key, mergeRestrictions(restrictions))
    }
    put(key, base.mergeCustomBody(other))
}

// The model and assistant can use different spellings. Never let a last-write win
// silently replace NONE or widen a function allowlist. Keep the original field names.
private fun mergeRestrictions(entries: List<CustomBody>): JsonObject = buildJsonObject {
    val seen = mutableMapOf<String, JsonElement>()
    for (entry in entries) {
        val fields = entry.value
        require(fields is JsonObject) { "Google functionCallingConfig must be an object" }
        for ((name, value) in fields) {
            val previous = seen.putIfAbsent(name.replace("_", "").lowercase(), value)
            require(previous == null || previous == value) { "Conflicting Google function calling restrictions: $name" }
            if (previous == null) put(name, value)
        }
    }
}
