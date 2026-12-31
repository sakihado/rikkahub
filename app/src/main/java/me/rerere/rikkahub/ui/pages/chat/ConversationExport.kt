package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.navigation3.runtime.NavKey
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Book04
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.sessionReceipt
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.ai.context.displayCard
import me.rerere.rikkahub.data.model.headerModel
import me.rerere.rikkahub.data.model.visibleMarks
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.ui.components.message.ChatMessageServerToolStep
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.TimelineBlock
import me.rerere.rikkahub.ui.components.message.tools.memoryToolTitle
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownDocumentCache
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.getActivity
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.rikkahub.utils.labelResource
import me.rerere.rikkahub.utils.title
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.ui.components.BitmapComposer
import me.rerere.ui.toast.ToastType
import me.rerere.ui.toast.rememberToasterState
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * 一份图片在导出文件里以什么形式存在。
 *
 * 纯文本格式（Markdown）里内嵌 base64 会让文件暴涨几个数量级，所以默认只留占位；
 * 将来加 HTML/PDF 这类能正常带图的格式时，只要在 [ChatExportFormat.defaultMedia] 上
 * 换成 [DataUri] 或 [Link]，导出逻辑不用改。
 */
enum class MediaCarrier {
    /** 只留一段占位文字，不写入任何图片数据 */
    Placeholder,

    /** 内嵌为 `data:image/...;base64,...`，单文件自包含但体积最大 */
    DataUri,

    /** 写入原始 url（file:// 等），文件小但换设备就失效 */
    Link,
}

private enum class ChatExportFormat(
    val extension: String,
    val mimeType: String,
    val defaultMedia: MediaCarrier,
) {
    Markdown("md", "text/markdown", MediaCarrier.Placeholder),
    Image("png", "image/png", MediaCarrier.DataUri),
}

private enum class ChatExportAction { Save, Share }

/** Only build the projection on explicit export, from the same committed selection as the timeline. */
internal fun Conversation.exportCards(selected: Set<kotlin.uuid.Uuid>): List<UIMessage> {
    val history = ContextHistory(this)
    return messageNodes.filter { it.id in selected }.map { history.displayCard(it.currentMessage) }
}

/**
 * 先选格式和选项，再决定「保存」（系统另存为，用户挑位置）还是「分享」（系统分享面板）。
 * 两种都是先在临时目录生成文件；保存时等用户选完位置再把文件拷过去。
 */
@Composable
fun ChatExportSheet(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    conversation: Conversation,
    selectedNodes: Set<kotlin.uuid.Uuid>
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val settings = LocalSettings.current
    var exportOptions by remember { mutableStateOf(ExportOptions()) }
    var format by rememberSaveable { mutableStateOf(ChatExportFormat.Markdown) }
    var exporting by remember { mutableStateOf<ChatExportAction?>(null) }
    // 另存为面板打开期间界面可能重建（比如旋转屏幕），待写入的临时文件路径要存下来
    var pendingSavePath by rememberSaveable { mutableStateOf<String?>(null) }

    fun onSaveDocumentResult(uri: Uri?) {
        val source = pendingSavePath?.let(::File) ?: return
        pendingSavePath = null
        if (uri == null) return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: error("Cannot open $uri")
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
            }.onSuccess {
                toaster.show(
                    context.getString(R.string.chat_page_export_success, uri.displayName(context) ?: source.name),
                    type = ToastType.Success,
                )
            }.onFailure {
                it.printStackTrace()
                toaster.show(context.getString(R.string.chat_page_export_failed, it.message.orEmpty()), type = ToastType.Error)
            }
        }
    }

    // CreateDocument 的 MIME 类型在构造时就定死了，每种格式一个
    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ChatExportFormat.Markdown.mimeType)
    ) { onSaveDocumentResult(it) }
    val saveImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ChatExportFormat.Image.mimeType)
    ) { onSaveDocumentResult(it) }

    fun export(action: ChatExportAction) {
        if (exporting != null) return
        // 面板关掉后多选会被清空，这里先把要导出的内容取出来
        val messages = conversation.exportCards(selectedNodes)
        val options = exportOptions
        val exportFormat = format
        exporting = action
        scope.launch {
            runCatching {
                when (exportFormat) {
                    ChatExportFormat.Markdown -> writeMarkdownExport(context, conversation, messages, options)
                    ChatExportFormat.Image -> writeImageExport(
                        context = context,
                        scope = scope,
                        density = density,
                        conversation = conversation,
                        messages = messages,
                        settings = settings,
                        options = options,
                    )
                }
            }.onSuccess { file ->
                onDismissRequest()
                when (action) {
                    ChatExportAction.Save -> {
                        pendingSavePath = file.path
                        when (exportFormat) {
                            ChatExportFormat.Markdown -> saveMarkdownLauncher.launch(file.name)
                            ChatExportFormat.Image -> saveImageLauncher.launch(file.name)
                        }
                    }

                    ChatExportAction.Share -> {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        shareFile(context, uri, exportFormat.mimeType)
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                it.printStackTrace()
                toaster.show(context.getString(R.string.chat_page_export_failed, it.message.orEmpty()), type = ToastType.Error)
            }
            exporting = null
        }
    }

    if (visible) {
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = stringResource(id = R.string.chat_page_export_format),
                    style = MaterialTheme.typography.titleLargeEmphasized,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ConnectedChoiceButtons(
                        options = ChatExportFormat.entries,
                        selected = format,
                        onSelect = { format = it },
                    ) { option, selected ->
                        ConnectedChoiceLabel(
                            text = when (option) {
                                ChatExportFormat.Markdown -> stringResource(R.string.chat_page_export_markdown)
                                ChatExportFormat.Image -> stringResource(R.string.media_kind_image)
                            },
                            selected = selected,
                            icon = when (option) {
                                ChatExportFormat.Markdown -> HugeIcons.File02
                                ChatExportFormat.Image -> HugeIcons.Image02
                            },
                        )
                    }
                    Text(
                        text = when (format) {
                            ChatExportFormat.Markdown -> stringResource(R.string.chat_page_export_markdown_desc)
                            ChatExportFormat.Image -> stringResource(R.string.chat_page_export_image_desc)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                CardGroup {
                    switchItem(
                        checked = exportOptions.includeReasoning,
                        onCheckedChange = { exportOptions = exportOptions.copy(includeReasoning = it) },
                    ) {
                        Text(stringResource(R.string.chat_page_export_include_reasoning))
                    }
                    if (format == ChatExportFormat.Markdown) {
                        switchItem(
                            checked = exportOptions.includeToolSteps,
                            onCheckedChange = { exportOptions = exportOptions.copy(includeToolSteps = it) },
                        ) {
                            Text(stringResource(R.string.chat_page_export_include_tool_steps))
                        }
                        switchItem(
                            checked = (exportOptions.media ?: format.defaultMedia) != MediaCarrier.Placeholder,
                            onCheckedChange = { embed ->
                                exportOptions = exportOptions.copy(
                                    media = if (embed) MediaCarrier.DataUri else MediaCarrier.Placeholder
                                )
                            },
                        ) {
                            Text(stringResource(R.string.chat_page_export_embed_images))
                        }
                    }
                    if (format == ChatExportFormat.Image) {
                        switchItem(
                            checked = exportOptions.expandReasoning,
                            enabled = exportOptions.includeReasoning,
                            onCheckedChange = { exportOptions = exportOptions.copy(expandReasoning = it) },
                        ) {
                            Text(stringResource(R.string.chat_page_export_image_expand_reasoning))
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatExportButton(
                        text = stringResource(R.string.common_save),
                        icon = HugeIcons.Download04,
                        loading = exporting == ChatExportAction.Save,
                        enabled = exporting == null,
                        tonal = true,
                        onClick = { export(ChatExportAction.Save) },
                        modifier = Modifier.weight(1f),
                    )
                    ChatExportButton(
                        text = stringResource(R.string.export_share),
                        icon = HugeIcons.Share04,
                        loading = exporting == ChatExportAction.Share,
                        enabled = exporting == null,
                        tonal = false,
                        onClick = { export(ChatExportAction.Share) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatExportButton(
    text: String,
    icon: ImageVector,
    loading: Boolean,
    enabled: Boolean,
    tonal: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val height = ButtonDefaults.MediumContainerHeight
    val content: @Composable RowScope.() -> Unit = {
        if (loading) {
            LoadingIndicator(modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
        } else {
            Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(text, style = ButtonDefaults.textStyleFor(height))
    }
    val buttonModifier = modifier.heightIn(min = height)
    val contentPadding = ButtonDefaults.contentPaddingFor(height)
    if (tonal) {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            shapes = ButtonDefaults.shapes(),
            contentPadding = contentPadding,
            modifier = buttonModifier,
            content = content,
        )
    } else {
        Button(
            onClick = onClick,
            enabled = enabled,
            shapes = ButtonDefaults.shapes(),
            contentPadding = contentPadding,
            modifier = buttonModifier,
            content = content,
        )
    }
}

private fun exportFileName(format: ChatExportFormat): String {
    val time = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
    return "chat-export-$time.${format.extension}"
}

private fun Uri.displayName(context: Context): String? = runCatching {
    context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

private suspend fun writeMarkdownExport(
    context: Context,
    conversation: Conversation,
    messages: List<UIMessage>,
    options: ExportOptions,
): File = withContext(Dispatchers.IO) {
    val markdown = buildMarkdownExport(context, conversation, messages, options, ChatExportFormat.Markdown)
    val file = context.appTempFolder.resolve(exportFileName(ChatExportFormat.Markdown))
    file.writeText(markdown)
    file
}

/**
 * 把图片 part 解析成能直接塞进 `![](...)` 的字符串。
 *
 * 返回 null 表示该承载方式不写入图片数据（[MediaCarrier.Placeholder]，
 * 或者 [MediaCarrier.Link] 但 url 本身就是 data URI —— 写出来还是膨胀）。
 * 这里只管"源"，不含 Markdown 语法，将来 HTML 导出复用同一行结果。
 */
private fun UIMessagePart.Image.toMediaSource(carrier: MediaCarrier): String? = when (carrier) {
    MediaCarrier.Placeholder -> null
    MediaCarrier.DataUri -> encodeBase64().getOrNull()?.base64
    MediaCarrier.Link -> url.takeIf { !it.startsWith("data:") }
}

/**
 * 正文里偶尔会混进模型直接吐出来的 data URI（不在 Image part 里），
 * 这类同样会把文件撑大，[MediaCarrier.Placeholder] 时一并抹成占位。
 *
 * 用扫描而不是正则：base64 允许换行，正则里的 `\s` 会一路吞到下一段内容。
 * 只清理 image/video/audio，text 类的 data URI 体积有限且可能有语义，原样保留。
 */
private fun String.stripInlineMediaData(placeholder: String): String {
    val mark = "data:"
    val sep = ";base64,"
    val out = StringBuilder(length)
    var i = 0
    while (true) {
        val start = indexOf(mark, i)
        if (start == -1) return out.append(this, i, length).toString()
        val sepIndex = indexOf(sep, start)
        if (sepIndex == -1) return out.append(this, i, length).toString()
        val mime = substring(start + mark.length, sepIndex)
        if (!mime.startsWith("image/") && !mime.startsWith("video/") && !mime.startsWith("audio/")) {
            out.append(this, i, start + mark.length)
            i = start + mark.length
            continue
        }
        var end = sepIndex + sep.length
        while (end < length) {
            val c = this[end]
            if (c == ')' || c == ']' || c == '"' || c == '\'') break
            val isSpace = c == ' ' || c == '\t' || c == '\r' || c == '\n'
            // base64 允许折行，但只有后面还接着 base64 字符时才算同一段，否则是正文
            if (isSpace && (end + 1 >= length || !this[end + 1].isBase64Char())) break
            end++
        }
        out.append(this, i, start).append(placeholder)
        i = end
    }
}

private fun Char.isBase64Char(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '+' || this == '/' || this == '='

private const val IMAGE_PLACEHOLDER = "[图片]"

private fun buildMarkdownExport(
    context: Context,
    conversation: Conversation,
    messages: List<UIMessage>,
    options: ExportOptions,
    format: ChatExportFormat,
): String = buildString {
    // 图片承载方式：选项没显式指定时跟随格式自带的默认值
    val mediaCarrier = options.media ?: format.defaultMedia
    append("# ${conversation.title}\n\n")
    append("*Exported on ${LocalDateTime.now().toLocalString()}*\n\n")

    messages.filterNot { it.isNoticeOnly }.forEach { message ->
        val role = if (message.role == MessageRole.USER) "**User**" else "**Assistant**"
        append("$role · *${message.createdAt.toJavaLocalDateTime().toLocalString()}*:\n\n")
        val marks = message.visibleMarks()
        var cursor = 0
        message.parts.forEachIndexed { index, raw ->
            val part = raw.sessionReceipt()
            val visible = when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> true
                is UIMessagePart.Reasoning -> options.includeReasoning && part.reasoning.isNotBlank()
                is UIMessagePart.Tool -> options.includeToolSteps
                else -> false
            }
            if (!visible) return@forEachIndexed
            val before = cursor
            while (cursor < marks.size && marks[cursor].start <= index) cursor++
            if (cursor > before) {
                val label = marks[cursor - 1].title(context).replace('\n', ' ').replace('\r', ' ')
                appendLine("\n> ${label.replace("<", "&lt;")}\n")
            }
            when (part) {
                is UIMessagePart.Text -> {
                    val text = if (mediaCarrier == MediaCarrier.Placeholder) {
                        part.text.stripInlineMediaData(IMAGE_PLACEHOLDER)
                    } else {
                        part.text
                    }
                    append(text)
                    appendLine()
                }

                is UIMessagePart.Image -> {
                    val source = part.toMediaSource(mediaCarrier)
                    if (source != null) {
                        append("![Image]($source)")
                    } else {
                        append(IMAGE_PLACEHOLDER)
                    }
                    appendLine()
                }

                is UIMessagePart.Reasoning -> {
                    part.reasoning.lines()
                        .filter { it.isNotBlank() }
                        .forEach {
                            append("> $it")
                            appendLine()
                        }
                    appendLine()
                }

                is UIMessagePart.Tool -> {
                    append("**Tool**: `${part.toolName}` · ${context.getString(part.labelResource)}")
                    appendLine()
                    if (part.toolCallId.isNotBlank()) {
                        append("- Call ID: `${part.toolCallId}`")
                        appendLine()
                    }

                    append("Input:")
                    appendLine()
                    append("```json")
                    appendLine()
                    append(JsonInstantPretty.encodeToString(part.inputAsJson()))
                    appendLine()
                    append("```")
                    appendLine()

                    if (part.output.isNotEmpty()) {
                        append("Output:")
                        appendLine()
                        part.output.forEach { outputPart ->
                            when (outputPart) {
                                is UIMessagePart.Text -> {
                                    append("```text")
                                    appendLine()
                                    append(outputPart.text)
                                    appendLine()
                                    append("```")
                                    appendLine()
                                }

                                is UIMessagePart.Reasoning -> {
                                    outputPart.reasoning.lines()
                                        .filter { it.isNotBlank() }
                                        .forEach {
                                            append("> $it")
                                            appendLine()
                                        }
                                }

                                is UIMessagePart.Image -> {
                                    val source = outputPart.toMediaSource(mediaCarrier)
                                    if (source != null) {
                                        append("![Tool Image]($source)")
                                    } else {
                                        append(IMAGE_PLACEHOLDER)
                                    }
                                    appendLine()
                                }

                                is UIMessagePart.Document -> {
                                    append("[Document: ${outputPart.fileName}](${outputPart.url})")
                                    appendLine()
                                }

                                is UIMessagePart.Video -> {
                                    append("[Video](${outputPart.url})")
                                    appendLine()
                                }

                                is UIMessagePart.Audio -> {
                                    append("[Audio](${outputPart.url})")
                                    appendLine()
                                }

                                else -> {}
                            }
                        }
                    }
                    appendLine()
                }

                else -> {}
            }
        }
        appendLine()
        append("---")
        appendLine()
    }
}

private suspend fun writeImageExport(
    context: Context,
    scope: CoroutineScope,
    density: Density,
    conversation: Conversation,
    messages: List<UIMessage>,
    settings: Settings,
    options: ExportOptions = ExportOptions()
): File {
    val documents = MarkdownDocumentCache()
    val projection = withContext(Dispatchers.Default) {
        TimelineProjection.project(
            display = ConversationDisplay(conversation, null),
            history = ContextHistory(conversation),
            markdownCache = documents,
            config = settings.timelineConfig().copy(
                includeReasoning = options.includeReasoning,
                includeNotices = false,
                selectedMessages = messages.mapTo(mutableSetOf()) { it.id },
            ),
        )
    }
    val composer = BitmapComposer(scope)
    val activity = context.getActivity() ?: error("Failed to get activity")

    val bitmap = composer.composableToBitmap(
        activity = activity,
        width = 540.dp,
        screenDensity = density,
        content = {
            CompositionLocalProvider(LocalSettings provides settings, LocalMarkdownDocumentCache provides documents) {
                ExportedChatImage(
                    conversation = conversation,
                    projection = projection,
                    documents = documents,
                    options = options
                )
            }
        }
    )

    try {
        return withContext(Dispatchers.IO) {
            val file = context.appTempFolder.resolve(exportFileName(ChatExportFormat.Image))
            FileOutputStream(file).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)) { "Failed to encode image" }
            }
            file
        }
    } finally {
        bitmap.recycle()
    }
}

data class ExportOptions(
    val includeReasoning: Boolean = true,
    val expandReasoning: Boolean = false,
    /** 是否导出工具调用与搜索步骤（含 input/output） */
    val includeToolSteps: Boolean = true,
    /** 图片承载方式；null 表示跟随当前导出格式的 [ChatExportFormat.defaultMedia] */
    val media: MediaCarrier? = null,
)

@Composable
private fun ExportedChatImage(
    conversation: Conversation,
    projection: TimelineProjection,
    documents: MarkdownDocumentCache,
    options: ExportOptions = ExportOptions()
) {
    val navBackStack = remember { mutableStateListOf<NavKey>() }
    val navigator = Navigator(navBackStack)
    val toasterState = rememberToasterState()
    RikkahubTheme {
        CompositionLocalProvider(
            LocalNavController provides navigator,
            LocalToaster provides toasterState
        ) {
            Surface(
                modifier = Modifier.width(540.dp) // like 1080p but with density independence
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = conversation.title,
                                style = MaterialTheme.typography.titleLargeEmphasized,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            )
                            Text(
                                text = "${LocalDateTime.now().toLocalString()}  rikka-ai.com",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // Use painterResource for the logo
                        val painter = painterResource(id = R.mipmap.ic_launcher_foreground)
                        Image(
                            painter = painter,
                            contentDescription = "Logo",
                            modifier = Modifier.size(60.dp)
                        )
                    }

                    // Messages
                    for (nodeId in projection.indexMap.nodeIds) {
                        val range = checkNotNull(projection.indexMap.nodeRange(nodeId))
                        val previous = projection.items.getOrNull(range.first - 1)
                        ExportedChatMessage(
                            projection = projection,
                            documents = documents,
                            range = range,
                            options = options,
                            prevMessage = previous?.let(projection::message),
                        )
                    }

                    // Watermark
                    Column {
                        Text(
                            text = stringResource(R.string.export_image_warning),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        )
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ExportedChatMessage(
    projection: TimelineProjection,
    documents: MarkdownDocumentCache,
    range: IntRange,
    prevMessage: UIMessage?,
    options: ExportOptions,
) {
    val message = projection.message(projection.items[range.first])
    val context = LocalContext.current
    val model = message.headerModel()
    // Always show model icon for assistant messages in exported images
    val showModelIcon = message.role == MessageRole.ASSISTANT && prevMessage?.role == MessageRole.USER
    val iconLabel = when {
        model?.modelId?.isNotBlank() == true -> model.modelId
        model?.displayName?.isNotBlank() == true -> model.displayName
        else -> "AI"
    }
    if (showModelIcon) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 8.dp)
        ) {
            AutoAIIcon(
                name = iconLabel,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .size(36.dp)
            )

            Text(
                text = iconLabel,
                style = MaterialTheme.typography.titleMediumEmphasized,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
    Column(
        modifier = Modifier.widthIn(max = 486.dp).fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
    ) {
        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
            var hasRenderedBlock = false
            for (index in range) {
                val item = projection.items[index]
                if (item is TimelineItem.Header || item is TimelineItem.Footer) continue
                val topSpacing = exportItemTopSpacing(hasRenderedBlock = hasRenderedBlock, item = item)
                hasRenderedBlock = true
                TimelineBlock(
                    item = item,
                    message = message,
                    documents = documents,
                    modifier = if (topSpacing > 0.dp) Modifier.padding(top = topSpacing) else Modifier,
                    thinking = { block ->
                        ChainOfThought(steps = block.steps, collapsedVisibleCount = block.steps.size) { step ->
                            when (step) {
                                is ThinkingStep.ReasoningStep -> ExportedReasoningStep(step.reasoning, options.expandReasoning)
                                is ThinkingStep.ToolStep -> ExportedToolStep(step.tool)
                                is ThinkingStep.ServerToolStep -> ChatMessageServerToolStep(tool = step.tool)
                                is ThinkingStep.NoticeStep -> Unit
                            }
                        }
                    },
                    attachment = { block ->
                        when (val part = block.part) {
                            is UIMessagePart.Image -> AsyncImage(
                                model = ImageRequest.Builder(context).data(part.url).allowHardware(false).crossfade(false).build(),
                                contentDescription = null,
                                modifier = Modifier.sizeIn(maxHeight = 300.dp).clip(MaterialTheme.shapes.medium),
                            )
                            is UIMessagePart.Document -> Text(part.fileName)
                            is UIMessagePart.Audio -> Text(stringResource(R.string.audio))
                            is UIMessagePart.Video -> Text(stringResource(R.string.video))
                            else -> Unit
                        }
                    },
                    translation = { text ->
                        CompositionLocalProvider(LocalMarkdownDocumentCache provides null) { MarkdownBlock(text) }
                    },
                )
            }
        }
    }
}

internal fun exportItemTopSpacing(
    hasRenderedBlock: Boolean,
    item: TimelineItem,
): androidx.compose.ui.unit.Dp = when {
    !hasRenderedBlock -> 0.dp
    item.continuesBubbleFromPrevious -> 0.dp
    else -> 8.dp
}

@Composable
private fun ChainOfThoughtScope.ExportedReasoningStep(
    reasoning: UIMessagePart.Reasoning,
    expanded: Boolean
) {
    val duration = reasoning.finishedAt?.let { endTime ->
        endTime - reasoning.createdAt
    } ?: (kotlin.time.Clock.System.now() - reasoning.createdAt)

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = {},
        icon = {
            Icon(
                painter = painterResource(R.drawable.deepthink),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = stringResource(R.string.deep_thinking),
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = MaterialTheme.colorScheme.secondary
            )
        },
        extra = if (duration > 0.seconds) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        } else {
            null
        },
        contentVisible = expanded,
        content = {
            MarkdownBlock(
                content = reasoning.reasoning,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    )
}

@Composable
private fun ChainOfThoughtScope.ExportedToolStep(
    tool: UIMessagePart.Tool
) {
    val title = when (tool.toolName) {
        "search_web" -> {
            val query = runCatching {
                tool.inputAsJson().jsonObject["query"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
            }.getOrDefault("")
            stringResource(R.string.chat_message_tool_search_web, query)
        }

        "scrape_web" -> stringResource(R.string.chat_message_tool_scrape_web)
        else -> memoryToolTitle(tool.toolName, runCatching { tool.inputAsJson() }.getOrNull())
            ?: stringResource(R.string.chat_message_tool_call_generic, tool.toolName)
    }
    ControlledChainOfThoughtStep(
        expanded = true,
        onExpandedChange = {},
        icon = {
            Icon(
                imageVector = when (tool.toolName) {
                    "search_web" -> HugeIcons.Search01
                    "scrape_web" -> HugeIcons.Earth
                    MemoryToolNames.DELETE -> HugeIcons.Book02
                    in MemoryToolNames.WRITES -> HugeIcons.Book04
                    else -> HugeIcons.Wrench01
                },
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = "${stringResource(tool.labelResource)} · $title",
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        contentVisible = false,
        content = null,
    )
}

private fun shareFile(context: Context, uri: Uri, mimeType: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        android.content.Intent.createChooser(
            intent,
            context.getString(R.string.chat_page_export_share_via)
        )
    )
}
