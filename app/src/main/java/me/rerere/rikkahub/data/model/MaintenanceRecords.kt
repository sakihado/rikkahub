package me.rerere.rikkahub.data.model

/** A failed source fingerprint is local planner state, never a diagnostic or a web field. */
internal fun ConversationContext.withRecord(record: MaintenanceRecord) = copy(
    records = (records + record.copy(attemptedSource = null)).takeLast(24),
    lastUnproductiveSource = when {
        record.result == "handoff" -> null
        record.attemptedSource != null -> record.attemptedSource
        else -> lastUnproductiveSource
    },
)
