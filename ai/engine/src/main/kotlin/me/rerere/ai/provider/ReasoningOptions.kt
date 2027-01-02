package me.rerere.ai.provider
import me.rerere.ai.core.ReasoningLevel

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
