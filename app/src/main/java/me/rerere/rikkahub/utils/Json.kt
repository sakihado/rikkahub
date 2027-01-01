package me.rerere.rikkahub.utils

import kotlinx.serialization.json.Json

val JsonInstantPretty by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
}
