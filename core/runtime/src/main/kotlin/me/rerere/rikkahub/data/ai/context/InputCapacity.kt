package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.provider.Model
import me.rerere.ai.registry.ModelRegistry

enum class WindowSource { USER, PROVIDER, CATALOG, UNKNOWN }

/** Only a shared window has to make room for output. An input-only cap already excludes it. */
data class InputCapacity(
    val window: Int?,
    val source: WindowSource,
    val providerInputLimit: Int?,
    val outputReserve: Int,
    val strictInputLimit: Int?,
    // Keep the channel ceiling even if the user picked a smaller planning window.
    val providerWindow: Int? = null,
) {
    private fun availableIn(size: Int?) = size?.let { (it - outputReserve).coerceAtLeast(0) } ?: Int.MAX_VALUE

    val chatSendLimit: Int get() = minOf(
        availableIn(providerWindow), providerInputLimit ?: Int.MAX_VALUE, strictInputLimit ?: Int.MAX_VALUE,
    )
    val available: Int get() = minOf(availableIn(window), chatSendLimit)
}

// Legacy non-default values remain effective. Old 1M values are ambiguous, not provider reports.
val Model.configuredWindow: Int? get() = contextLength.takeIf {
    it > 0 && (contextLengthExplicit || it != Model.DEFAULT_CONTEXT_LENGTH && it != providerContextLength)
}

fun Model.inputCapacity(reserve: Int? = null, strict: Int? = null): InputCapacity {
    val user = configuredWindow
    val channel = providerContextLength?.takeIf { it > 0 }
    val input = providerInputLimit?.takeIf { it > 0 }
    // In particular, don't reinterpret a channel's independent input limit as a catalog window.
    val (window, source) = when {
        channel != null && (user == null || channel <= user) -> channel to WindowSource.PROVIDER
        user != null -> user to WindowSource.USER
        input != null || modelId.isBlank() -> null to WindowSource.UNKNOWN
        else -> ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId)?.takeIf { it > 0 }
            ?.let { it to WindowSource.CATALOG } ?: (null to WindowSource.UNKNOWN)
    }
    return InputCapacity(
        window, source, input,
        reserve?.takeIf { it > 0 } ?: minOf(4096, (window ?: Int.MAX_VALUE) / 8),
        strict?.takeIf { it > 0 }, providerWindow = channel,
    )
}

/** Planning headroom, not a requested length or a claim about the provider's output support. */
fun Model.compressionReserve(): Int = inputCapacity().window?.let { window ->
    minOf((window / 4).coerceAtLeast(1), (window / 8).coerceIn(4096, 16384))
} ?: 4096
