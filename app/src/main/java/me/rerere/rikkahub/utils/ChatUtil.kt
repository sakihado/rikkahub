package me.rerere.rikkahub.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.Navigator
import kotlin.uuid.Uuid

private const val TAG = "ChatUtil"

fun navigateToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
    assistantId: Uuid? = null,
    projectId: Uuid? = null,
) {
    Log.i(TAG, "navigateToChatPage: navigate to $chatId")
    navigator.navigateToChat(
        Screen.Chat(
            id = chatId.toString(),
            text = initText,
            files = initFiles.map { it.toString() },
            nodeId = nodeId?.toString(),
            assistantId = assistantId?.toString(),
            projectId = projectId?.toString(),
        )
    )
}

fun Context.copyMessageToClipboard(message: UIMessage) {
    this.writeClipboardText(message.copyText(this))
}

private val ALLOWED_MIME_TYPES = setOf(
    "text/plain", "text/html", "text/css", "text/javascript", "text/csv", "text/xml",
    "application/json", "application/javascript", "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/epub+zip",
)

private val TEXT_AND_CODE_EXTENSIONS = setOf(
    "txt", "md", "csv", "json", "jsonl", "js", "jsx", "mjs", "cjs",
    "html", "htm", "css", "scss", "less", "vue", "svelte", "xml", "agc",
    "py", "rb", "lua", "sql", "java", "kt", "ts", "tsx", "mts", "cts",
    "dart", "php", "swift", "go", "scala",
    "bat", "cmd", "ps1", "psm1", "sh", "bash", "zsh", "fish",
    "c", "h", "cpp", "cc", "cxx", "hpp", "hh", "hxx",
    "rs", "cs", "markdown", "mdx", "log", "conf", "config", "diff", "patch",
    "toml", "ini", "env", "gradle", "kts", "properties",
    "proto", "graphql", "gql", "yml", "yaml",
)

private val DOCUMENT_BINARY_EXTENSIONS = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "epub",
)

private val IMAGE_FILE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif",
)

private val VIDEO_FILE_EXTENSIONS = setOf(
    "mp4", "m4v", "mov", "webm", "mkv", "avi", "flv", "mpg", "mpeg", "3gp", "3gpp", "wmv",
)

private val AUDIO_FILE_EXTENSIONS = setOf(
    "mp3", "wav", "aac", "ogg", "oga", "flac", "m4a", "opus", "amr", "mid", "midi",
)

private val ALLOWED_FILE_EXTENSIONS =
    TEXT_AND_CODE_EXTENSIONS +
        DOCUMENT_BINARY_EXTENSIONS +
        IMAGE_FILE_EXTENSIONS +
        VIDEO_FILE_EXTENSIONS +
        AUDIO_FILE_EXTENSIONS

fun isAllowedFileType(fileName: String, mime: String): Boolean {
    val normalizedMime = mime.lowercase()
    if (
        normalizedMime in ALLOWED_MIME_TYPES ||
        normalizedMime.startsWith("text/") ||
        (normalizedMime.startsWith("image/") && normalizedMime != "image/svg+xml") ||
        normalizedMime.startsWith("video/") ||
        normalizedMime.startsWith("audio/")
    ) {
        return true
    }
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return extension in ALLOWED_FILE_EXTENSIONS
}

/**
 * Classifies a user-picked file into [UIMessagePart.Image], [UIMessagePart.Video],
 * [UIMessagePart.Audio], or [UIMessagePart.Document] while guarding text/code extensions
 * (such as `.ts` TypeScript files often misreported as `video/mp2t` by OS MIME tables).
 */
fun buildPickedAttachmentPart(
    localUrl: String,
    fileName: String,
    mime: String,
): UIMessagePart {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val normalizedMime = mime.lowercase()

    if (ext in TEXT_AND_CODE_EXTENSIONS) {
        val safeTextMime = if (
            normalizedMime.startsWith("video/") ||
            normalizedMime.startsWith("audio/") ||
            normalizedMime == "application/octet-stream" ||
            normalizedMime.isBlank()
        ) {
            "text/plain"
        } else {
            mime
        }
        return UIMessagePart.Document(url = localUrl, fileName = fileName, mime = safeTextMime)
    }

    if (ext in DOCUMENT_BINARY_EXTENSIONS || normalizedMime in ALLOWED_MIME_TYPES) {
        val docMime = when {
            ext == "pdf" -> "application/pdf"
            ext == "epub" -> "application/epub+zip"
            else -> mime.ifBlank { "application/octet-stream" }
        }
        return UIMessagePart.Document(url = localUrl, fileName = fileName, mime = docMime)
    }

    if (ext in IMAGE_FILE_EXTENSIONS || (normalizedMime.startsWith("image/") && normalizedMime != "image/svg+xml")) {
        return UIMessagePart.Image(localUrl)
    }

    if (ext in VIDEO_FILE_EXTENSIONS || normalizedMime.startsWith("video/")) {
        return UIMessagePart.Video(localUrl)
    }

    if (ext in AUDIO_FILE_EXTENSIONS || normalizedMime.startsWith("audio/")) {
        return UIMessagePart.Audio(localUrl)
    }

    return UIMessagePart.Document(
        url = localUrl,
        fileName = fileName,
        mime = mime.ifBlank { "text/plain" },
    )
}
