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

// In v2 these are coordinates inside one immutable input/response. Include the actual local
// decision and result: an identical replacement or a reused provider call ID is not a receipt.
fun UIMessage.blockVersion(index: Int): String {
    val part = parts[index].version()
    val site = originalSite ?: return part
    return fingerprint("${site.candidateId}:${site.questionId}:${site.stepId}:${site.personal}:$id:$index:${site.receipts[index]}:$part")
}

fun UIMessage.version(count: Int = parts.size): String = fingerprint(
    role.name + (0 until count).joinToString(":") { blockVersion(it) },
)
