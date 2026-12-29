package me.rerere.rikkahub.data.model

import android.net.Uri
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart

/** Include hidden candidates and supplements. The display projection does not contain every attachment. */
internal inline fun MessageNode.forEachStoredParts(visit: (List<UIMessagePart>) -> Unit) {
    val history = candidates
    if (history == null) {
        for (message in messages) visit(message.parts)
        return
    }
    for (candidate in history) for (entry in candidate.pending) visit(entry.input.parts)
    for (candidate in history) for (item in candidate.originals) {
        when (item) {
            is AuthoredText -> visit(item.parts)
            is ImportedMaterial -> visit(item.parts)
            is RemoteObservation -> visit(item.changes.values.toList())
            is HistoryInput -> visit(item.parts)
            is ModelResponse -> visit(item.blocks.mapNotNull {
                (it as? ResponseBlock.Content)?.part ?: (it as? ResponseBlock.External)?.part
            })
            is LocalResult -> visit(item.output)
            else -> Unit
        }
    }
}

internal fun Conversation.storedFileUrls(): Set<String> = buildSet {
    for (node in messageNodes) node.forEachStoredParts { addAll(it.localFileUrls()) }
}

internal val Conversation.files: List<Uri>
    get() = storedFileUrls().map { it.toUri() }

/** 本地附件引用，包含工具结果中的嵌套附件。 */
internal fun List<UIMessagePart>.localFileUrls(): Set<String> = buildSet {
    this@localFileUrls.forEach { part ->
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Tool -> {
                addAll(part.output.localFileUrls())
                null
            }

            else -> null
        }
        if (url?.startsWith("file://") == true) add(url)
    }
}

/** 替换本地附件的地址，覆盖范围与 [localFileUrls] 一致，包含工具结果中的嵌套附件。 */
internal fun UIMessagePart.mapLocalFileUrls(transform: (String) -> String): UIMessagePart {
    fun String.mapped() = if (startsWith("file://")) transform(this) else this
    return when (this) {
        is UIMessagePart.Image -> copy(url = url.mapped())
        is UIMessagePart.Document -> copy(url = url.mapped())
        is UIMessagePart.Video -> copy(url = url.mapped())
        is UIMessagePart.Audio -> copy(url = url.mapped())
        is UIMessagePart.Tool -> copy(output = output.map { it.mapLocalFileUrls(transform) })
        else -> this
    }
}
