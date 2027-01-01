package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** How to combine requests, not permission to register a tool or start a search. */
@Serializable
enum class GoogleToolPolicy {
    @SerialName("manual_exclusive") MANUAL_EXCLUSIVE,
    @SerialName("separate_request") SEPARATE_REQUEST,
    @SerialName("native_mixed") NATIVE_MIXED,
}

@Serializable
enum class GoogleToolEncoding {
    @SerialName("standard") STANDARD,
    @SerialName("snake_case") SNAKE_CASE,
}

@Serializable
data class GoogleToolOptions(
    val policy: GoogleToolPolicy,
    val encoding: GoogleToolEncoding = GoogleToolEncoding.STANDARD,
)

private val vertexInteractionsLocations = setOf("global", "us", "eu")
private val conservative = GoogleToolOptions(GoogleToolPolicy.MANUAL_EXCLUSIVE)
private val native = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED)

/** Immutable facts about the actual connection. Never write effective values back to the setting. */
class GoogleCompatibility internal constructor(setting: ProviderSetting.Google) {
    val profile = setting.effectiveClientCompat
    val simulated = profile != ClientCompatProfile.NONE
    val protocol = if (setting.useInteractionsApi && !simulated &&
        (!setting.vertexAI || setting.useServiceAccount && setting.location in vertexInteractionsLocations)
    ) ProviderProtocol.GOOGLE_INTERACTIONS else ProviderProtocol.GOOGLE_GENERATE_CONTENT

    // A missing simulation override must not inherit the ordinary connection's opt-in, or
    // another profile's. The legacy mode only ever applied to ordinary generateContent.
    val options = when (profile) {
        ClientCompatProfile.ANTIGRAVITY -> setting.antigravityTools ?: conservative
        ClientCompatProfile.DSH -> setting.dshTools ?: conservative
        else -> setting.normalTools ?: when {
            protocol == ProviderProtocol.GOOGLE_INTERACTIONS -> native
            else -> when (setting.builtInToolCompatMode) {
                GoogleBuiltInToolCompatMode.STANDARD -> native
                GoogleBuiltInToolCompatMode.SNAKE_CASE_TOOL_CONFIG -> native.copy(encoding = GoogleToolEncoding.SNAKE_CASE)
                GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS -> conservative
            }
        }
    }
    val allowsMixedTools = options.policy == GoogleToolPolicy.NATIVE_MIXED

    // Vertex standard accepts mixed tools without this opt-in and may reject the opaque
    // search signatures it would otherwise return. Interactions has its own flat tools.
    val toolConfigEncoding = options.encoding.takeIf {
        allowsMixedTools && protocol == ProviderProtocol.GOOGLE_GENERATE_CONTENT &&
            (!setting.vertexAI || it != GoogleToolEncoding.STANDARD)
    }
    val allowsNativeServerHistory = !simulated || allowsMixedTools
}
