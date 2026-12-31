package me.rerere.ai.provider

import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
import me.rerere.ai.provider.providers.claude.claudeReasoning
import me.rerere.ai.provider.providers.google.googleReasoning
import me.rerere.ai.provider.providers.google.interactionsReasoning
import me.rerere.ai.provider.providers.grok.GROK_CAPABILITIES
import me.rerere.ai.provider.providers.openai.chatReasoning
import me.rerere.ai.provider.providers.openai.responseCapabilities
import me.rerere.ai.provider.providers.openai.responsesReasoning
import me.rerere.ai.util.generationReserved
import me.rerere.ai.util.withGenerationOptions
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun JsonArray?.readEfforts(id: String, owner: Uuid?): ReasoningCatalog? {
    this ?: return null
    val efforts = mapNotNull { row ->
        val value = if (row is JsonObject) row["effort"] ?: row["value"] else row
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    }.distinct()
    if (isNotEmpty() && efforts.isEmpty()) return null
    return ReasoningCatalog(id, owner, efforts)
}

/** Client intent vs. distinct wire choices. A missing key means omission, not explicit AUTO/OFF.
 * Catalog hints are advisory: absent is not the same as a channel listing no efforts. */
data class ReasoningOptions(
    val selected: ReasoningLevel,
    val protocol: ProviderProtocol,
    val enabledOnModel: Boolean,
    val declaredEfforts: List<String>?,
    val requests: Map<ReasoningLevel, ReasoningRequest>,
) {
    val requested get() = requests.getValue(selected)
    val distinctChoices get() = requests.keys.groupBy { requests.getValue(it).fields }.values

    // Only offer choices that actually change the outbound fields. Keep the selected spelling
    // within its group: opening/closing the picker must never normalize MAX to XHIGH, etc.
    val controls: List<ReasoningLevel> get() = distinctChoices.mapNotNull { levels ->
        if (selected in levels) return@mapNotNull selected
        val representative = levels.first()
        val fields = requests.getValue(representative).fields
        val effort = fields["reasoning.effort"] ?: fields["reasoning_effort"]
        if (effort != null && declaredEfforts != null && effort !in declaredEfforts) return@mapNotNull null
        levels.firstOrNull { it.effort == effort } ?: representative
    }.sorted()

    fun equivalent(level: ReasoningLevel) = distinctChoices.single { level in it }

}

data class ReasoningRequest(
    val fields: Map<String, String>,
    val overridden: Boolean,
    val protected: Boolean,
)

// Project known leaves only, never a merged custom object or an arbitrary string from a body.
private val paths = listOf(
    "reasoning_effort", "reasoning.effort", "reasoning.enabled", "thinking.type", "thinking.budget_tokens",
    "enable_thinking", "thinking_mode", "output_config.effort", "generation_config.thinking_level",
    "generationConfig.thinkingConfig.thinkingLevel", "generationConfig.thinkingConfig.thinkingBudget",
).map { it.split('.') }
private val labels = setOf("none", "off", "auto", "minimal", "low", "medium", "high", "xhigh", "max",
    "true", "false", "disabled", "enabled", "adaptive", "on")

private fun JsonObject.fields() = buildMap {
    for (path in paths) {
        val leaf = path.fold(this@fields as kotlinx.serialization.json.JsonElement?) { value, key ->
            (value as? JsonObject)?.get(key)
        } ?: continue
        val scalar = leaf as? JsonPrimitive
        val display = when {
            scalar == null -> "custom"
            scalar.content in labels -> scalar.content
            path.last() in setOf("thinkingBudget", "budget_tokens") -> scalar.intOrNull?.toString() ?: "custom"
            else -> "custom"
        }
        put(path.joinToString("."), display)
    }
}

/** Same adapter fragments and final recursive merge as dispatch, without preparing history or tools. */
fun ProviderSetting.reasoningOptions(
    params: TextGenerationParams,
    capabilities: ProviderCapabilities = ProviderCapabilities.resolve(this, params.model),
): ReasoningOptions {
    val protocol = checkNotNull(capabilities.protocol)
    val reserved = generationReserved()
    val protected = params.customBody.any { body ->
        body.key.lowercase() in reserved && paths.any { it.first() == body.key }
    }
    fun encode(p: TextGenerationParams) = when (this) {
        is ProviderSetting.OpenAI -> if (protocol == ProviderProtocol.OPENAI_RESPONSES) {
            responsesReasoning(p, responseCapabilities())
        } else chatReasoning(p, baseUrl.toHttpUrlOrNull()?.host.orEmpty())
        is ProviderSetting.ChatGPT -> responsesReasoning(p, CODEX_CAPABILITIES)
        is ProviderSetting.Grok -> responsesReasoning(p, GROK_CAPABILITIES)
        is ProviderSetting.Claude -> claudeReasoning(p)
        is ProviderSetting.Google -> buildJsonObject {
            if (protocol == ProviderProtocol.GOOGLE_INTERACTIONS) put("generation_config", interactionsReasoning(p))
            else put("generationConfig", googleReasoning(p))
        }
    }
    return ReasoningOptions(params.reasoningLevel, protocol, ModelAbility.REASONING in params.model.abilities,
        capabilities.declaredEfforts, ReasoningLevel.entries.associateWith { level ->
            val base = encode(params.copy(reasoningLevel = level))
            val fields = base.withGenerationOptions(params, reserved).fields()
            ReasoningRequest(fields, base.fields() != fields, protected)
        })
}
