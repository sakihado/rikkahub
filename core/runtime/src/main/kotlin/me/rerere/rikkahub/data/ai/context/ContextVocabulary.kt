package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.Serializable

@Serializable
enum class ContextAction {
    PIN_BODY, PIN_ALL, UNPIN_BODY, UNPIN_ALL, PIN_TOOL, UNPIN_TOOL, TRIM, NEXT, CANCEL_NEXT,
    PREVIEW, SUMMARY, RESTORE, READ, EXCLUDE, INCLUDE,
}

@Serializable
enum class MaintenanceIntent {
    SMART, TRIM_ONLY, HANDOFF, CLEAN_TOOLS, FINISHED, TARGET;

    val directed get() = this == CLEAN_TOOLS || this == FINISHED || this == TARGET
}

@Serializable
enum class MaintenanceScope { AUTO, ALL, BEFORE, MESSAGE, PHASE, BATCHES }

@Serializable
enum class MaintenanceGoal { AUTO, RELEASE, SIZE, MAX }
