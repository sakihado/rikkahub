package me.rerere.rikkahub.data.ai.context

import java.util.WeakHashMap
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

// Immutable canonical parts are shared across streaming snapshots. Do not serialize the history per token.
private val versions = WeakHashMap<UIMessagePart, String>()

fun UIMessagePart.version(): String {
    synchronized(versions) { versions[this]?.let { return it } }
    val version = fingerprint(JsonInstant.encodeToString<UIMessagePart>(this))
    synchronized(versions) { versions[this] = version }
    return version
}

fun UIMessage.version(count: Int = parts.size): String = fingerprint(
    role.name + parts.take(count).joinToString(":") { it.version() },
)
