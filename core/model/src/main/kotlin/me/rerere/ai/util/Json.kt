package me.rerere.ai.util

import kotlinx.serialization.json.Json

// Protocol and part metadata omit nulls. Stored records use JsonInstant instead.
val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
