package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.transformers.attachmentMarker
import me.rerere.rikkahub.data.model.canOmitAttachment
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

private data class SourceFile(val origin: String, val path: String)

// Older originals can identify repeated reads under one binding, not a read and
// a different operation. Never assign an old call today's workspace by path.
private fun UIMessagePart.Tool.sourceFile(path: String, key: Pair<Uuid, Int>): SourceFile {
    val origin = materialSource?.takeIf { it.isNotBlank() }?.let { "material:$it" }
        ?: executionScope?.takeIf { it.isNotBlank() }?.let { "legacy:$toolName:$it" }
        ?: "unbound:$key"
    return SourceFile(origin, path)
}

private data class Page(val source: SourceFile, val start: Int, val end: Int)
private data class FileOp(val key: Pair<Uuid, Int>, val position: Int, val page: Page?, val write: Boolean)

private fun String.jsonObjectOrNull() = runCatching { JsonInstant.parseToJsonElement(this) as? JsonObject }.getOrNull()
private fun JsonObject.absolutePath() = (get("path") as? JsonPrimitive)?.takeIf { it.isString && it.content.startsWith('/') }?.content

private fun UIMessagePart.Tool.fileResult(): JsonObject? {
    if (!recoverable) return null
    val result = (output.singleOrNull() as? UIMessagePart.Text)?.text?.jsonObjectOrNull() ?: return null
    return result.takeUnless { "error" in it || (it["success"] as? JsonPrimitive)?.booleanOrNull == false }
}

// Prefer the actual result path. Older success-only receipts have just the input path.
private fun UIMessagePart.Tool.changedPath(): String? {
    val result = fileResult() ?: return null
    // A no-op, failure or incomplete receipt is not a new version. A supplied
    // result path must be usable; never silently rebind it to a different input.
    if ("status" in result && result["status"] != JsonPrimitive("success")) return null
    if ("replacements" in result && ((result["replacements"] as? JsonPrimitive)?.intOrNull ?: 0) <= 0) return null
    if (result["success"] == JsonPrimitive(true) && "path" !in result) return input.jsonObjectOrNull()?.absolutePath()
    val size = (result["sizeBytes"] as? JsonPrimitive)?.longOrNull
    return result.absolutePath()?.takeIf { result["success"] == JsonPrimitive(true) || size != null && size >= 0 }
}

// A digest distinguishes observations of this exact range. The body is never an object identifier.
private fun UIMessagePart.Tool.readPage(key: Pair<Uuid, Int>): Pair<Page, String>? {
    val obj = fileResult() ?: return null
    fun field(name: String) = obj[name] as? JsonPrimitive
    val path = obj.absolutePath() ?: return null
    val start = field("startLine")?.intOrNull ?: return null
    val end = field("endLine")?.intOrNull ?: return null
    val total = field("totalLines")?.intOrNull ?: return null
    val text = field("text")?.takeIf { it.isString }?.content ?: return null
    if (start !in 1..end || end > total || field("hasMore")?.booleanOrNull != (end < total)) return null
    return Page(sourceFile(path, key), start, end) to fingerprint("$total:$text")
}

// Only distinct, successful observations in the open phase enter these groups, newest first.
private fun List<FileOp>.revisions(): List<FileOp> {
    val reads = filter { it.page != null }
    if (reads.isNotEmpty() && any { it.write }) return filter { it.page != null || it.write }
    return reads.groupBy { it.page }.values.filter { it.size > 1 }.flatten()
}

private fun List<FileOp>.continuousReads(): List<FileOp> {
    val connected = mutableSetOf<Page>()
    var furthest: Page? = null
    for (page in mapNotNull { it.page }.distinct().sortedBy { it.start }) {
        val previous = furthest
        if (previous != null && page.start - 1 <= previous.end) {
            connected += previous
            connected += page
        }
        if (previous == null || page.end > previous.end) furthest = page
    }
    return filter { it.page in connected }
}

// Limited hints, not a document parser. A comma or newline before another file belongs to the list.
private const val FILE_NAME = """(?:[A-Za-z0-9_.-]*/[A-Za-z0-9_./-]+|[A-Za-z0-9_-]+\.[A-Za-z0-9]+|[A-Za-z][A-Za-z0-9_-]*\d)"""
private val fileName = Regex("""(?<![A-Za-z0-9_.-])$FILE_NAME(?![A-Za-z0-9_.-])""")
private val clauseSplit = Regex("""[。;；?？!！]|\.(?=\s|$)|[,，\n](?![\s`*\-]*$FILE_NAME)""")
private val negated = Regex("不需|不用|无需|不要|不必|不再|do not|don't|no need", RegexOption.IGNORE_CASE)
private const val READ_ACTION = "通读|完整阅读|read (?:the )?(?:whole|entire|full)"
private val fullRead = Regex("$READ_ACTION|全文|整本|逐行|in full", RegexOption.IGNORE_CASE)
private val compare = Regex("""对比|比较|\b(?:compare|diff)\b""", RegexOption.IGNORE_CASE)
private val versions = Regex("""旧稿|新旧版本|版本差异|\bversions\b""", RegexOption.IGNORE_CASE)
private val resumeReading = Regex("""(?:但|请|只|\bbut|\bplease)\s*(?:${compare.pattern}|$READ_ACTION)""", RegexOption.IGNORE_CASE)

private val moduleList = Regex("""(?:模块|\bmodules?\s+)\s*(\d+(?:\s*(?:和|与|、|and|&)\s*\d+)*)""", RegexOption.IGNORE_CASE)
private val number = Regex("""\d+""")
private val moduleStem = Regex("""module[-_]?\d+""", RegexOption.IGNORE_CASE)

// Keep the request before a prohibition. Within its scope only an explicit new action
// can resume the hint, not a trailing version label or a filename such as diff.kt.
private fun positiveSpans(task: String): List<String> = clauseSplit.split(task).flatMap { clause ->
    negated.split(clause).mapIndexedNotNull { i, span ->
        if (i == 0) return@mapIndexedNotNull span
        val masked = fileName.replace(span) { " ".repeat(it.value.length) }
        resumeReading.find(masked)?.let { span.substring(it.range.first) }
    }
}

// A module number is shorthand for a filename, not for every path or body containing it.
// Only fall back to a single numbered series explicitly named in the question (e.g. r1 … r9).
private fun Set<String>.moduleNames(spans: List<String>): Map<String, List<String>> {
    val stems = filter(moduleStem::matches).ifEmpty {
        val series = spans.flatMap { span ->
            fileName.findAll(span).map { it.value }.distinct().filter { it.last().isDigit() && '/' !in it && '.' !in it }
                .groupBy { it.dropLastWhile(Char::isDigit) }.filterValues { it.size >= 2 }.keys
        }.distinct().singleOrNull() ?: return emptyMap()
        filter { it.dropLastWhile(Char::isDigit) == series }
    }
    return stems.groupBy { it.takeLastWhile(Char::isDigit) }
}

private fun ContextHistory.markReading(
    task: String,
    files: Map<SourceFile, List<FileOp>>,
    mark: (Pair<Uuid, Int>, UseSignal) -> Unit,
) {
    if (files.isEmpty()) return
    val spans = positiveSpans(task)
    val byPath = files.keys.groupBy { it.path }
    val byStem by lazy { byPath.keys.groupBy { it.substringAfterLast('/').substringBeforeLast('.') } }
    val modules by lazy { byStem.keys.moduleNames(spans) }
    val hasNames by lazy { fileName.containsMatchIn(task) || moduleList.containsMatchIn(task) }
    fun named(name: String): SourceFile? {
        val path = when {
            name.startsWith('/') -> name
            '.' !in name && '/' !in name -> byStem[name]?.singleOrNull()
            else -> byPath.keys.singleOrNull { it.endsWith("/$name") }
        } ?: return null
        val sources = byPath[path] ?: return null
        if (sources.size == 1) return sources.first()
        // Never join scopes. Prefer a unique observed comparison, otherwise the latest use.
        return sources.singleOrNull { files.getValue(it).revisions().isNotEmpty() } ?: sources.first()
    }
    val recentFiles by lazy {
        val current = modelBranch.questionStart
        val previous = modelBranch.take(current).indexOfLast { it.startsTurn }.coerceAtLeast(0)
        // A new observation may complete a pair begun last turn, not revive unrelated files.
        val touched = files.values.filter { it.first().position >= current }
        touched.ifEmpty { files.values }.map { ops -> ops.takeWhile { it.position >= previous } }
    }
    for (span in spans) {
        val instruction = fileName.replace(span, " ")
        val reading = fullRead.containsMatchIn(instruction)
        val revision = versions.containsMatchIn(instruction)
        val comparing = revision || compare.containsMatchIn(instruction)
        if (!reading && !comparing) continue
        val names = fileName.findAll(span).map { it.value.trimEnd('.') }.toMutableSet()
        for (list in moduleList.findAll(instruction)) {
            for (n in number.findAll(list.groupValues[1])) {
                modules[n.value]?.singleOrNull()?.let(names::add)
            }
        }
        if (hasNames) {
            for (source in names.mapNotNull(::named).distinct()) {
                for (op in files.getValue(source)) {
                    if (comparing) mark(op.key, UseSignal.COMPARISON)
                    if (reading && !op.write) mark(op.key, UseSignal.FULL_READ)
                }
            }
            continue
        }
        // A generic comparison has no file dependency. Even a version or full-read hint
        // without a name must resolve to one concrete set of observations, not an entire turn.
        if (revision) recentFiles.map { it.revisions() }.singleOrNull { it.isNotEmpty() }
            ?.forEach { mark(it.key, UseSignal.COMPARISON) }
        if (reading) recentFiles.map { it.continuousReads() }.singleOrNull { it.isNotEmpty() }
            ?.forEach { mark(it.key, UseSignal.FULL_READ) }
    }
}

internal fun ContextHistory.useSignals(
    recent: Set<BatchKey>,
): Map<Pair<Uuid, Int>, Set<UseSignal>> {
    val explicit = work.active
    val processed = work.processed
    val task = questionText
    val reading = compare.containsMatchIn(task) || versions.containsMatchIn(task) || fullRead.containsMatchIn(task)
    val end = work.phaseEnd
    fun ContextUnit.historical() = end != null && (position(byId.getValue(messageId)) < end.branch.lastIndex ||
        messageId == end.branch.last() && index < end.throughParts)
    val seen = mutableMapOf<Page, MutableSet<String>>()
    val refs = mutableSetOf<String>()
    val recalls = mutableMapOf<String, MutableList<Pair<Uuid, Int>>>()
    val signals = mutableMapOf<Pair<Uuid, Int>, MutableSet<UseSignal>>()
    val files = mutableMapOf<SourceFile, MutableList<FileOp>>()
    fun mark(key: Pair<Uuid, Int>, reason: UseSignal) {
        signals.getOrPut(key) { mutableSetOf() }.add(reason)
    }
    for (unit in units.asReversed()) {
        // A text handoff cannot replace an attachment the compressor did not see. This is
        // selection policy for new plans, not a reinterpretation of existing covered slices.
        if (unit.part.isAttachmentPart() && !unit.part.isOmitted() && !unit.covered) {
            mark(unit.key, UseSignal.ATTACHMENT)
            continue
        }
        val key = unit.key
        val isHistorical = unit.historical()
        if (isHistorical) mark(key, UseSignal.CLOSED_PHASE)
        val tool = unit.part as? UIMessagePart.Tool ?: continue
        if ((unit.covered || unit.folded) && (processed.isEmpty() || tool.toolName != "conversation_history")) continue
        val message = byId.getValue(unit.messageId)
        if (message.isSynthetic || unit.index >= (message.committedPartCount ?: message.parts.size)) continue
        val recentUse = !isHistorical && unit.batch in recent && tool.isLocallyOwned &&
            tool.executionScope != null && tool.finishedAt != null && !tool.lacksFinalResult
        if (tool.toolName == "conversation_history") {
            // A successful recent read is only a hint. Do not promote the copied page or persist it as a note.
            tool.recalledRef()?.let { ref ->
                recalls.getOrPut(ref) { mutableListOf() }.add(key)
                if (recentUse) refs.add(ref)
            }
        }
        if (unit.covered || unit.folded) continue
        fun record(source: SourceFile, page: Page? = null, write: Boolean = false) {
            if (!reading || isHistorical) return
            val pos = modelPositions.getValue(unit.messageId)
            files.getOrPut(source) { mutableListOf() }.add(FileOp(key, pos, page, write))
        }
        if (tool.toolName == "workspace_write_file" || tool.toolName == "workspace_edit_file") {
            if (recentUse) mark(key, UseSignal.RECENT_ACCESS)
            if (reading) tool.changedPath()?.let { record(tool.sourceFile(it, key), write = true) }
            continue
        }
        if (tool.toolName != "workspace_read_file") continue
        if (unit.representation == Representation.PREVIEW) {
            // An archived result can be named but cannot establish continuity or a revision.
            if (reading && tool.recoverable) {
                tool.input.jsonObjectOrNull()?.absolutePath()?.let { record(tool.sourceFile(it, key)) }
            }
            continue
        }
        val (page, version) = tool.readPage(key) ?: continue
        val versions = seen.getOrPut(page) { mutableSetOf() }
        if (versions.add(version)) record(page.source, page) else mark(key, UseSignal.DUPLICATE)
        if (versions.size > 1) mark(key, UseSignal.SUPERSEDED)
        if (recentUse) mark(key, UseSignal.RECENT_ACCESS)
    }
    markReading(task, files, ::mark)
    if (explicit.isNotEmpty() || processed.isNotEmpty() || refs.isNotEmpty() || recalls.isNotEmpty()) {
        // The alias, not an occurrence of similar text or a matching path, identifies the original.
        for (item in modelBranch.evidence(textParts = (explicit + refs + recalls.keys).any { it.startsWith("p:") })) {
            for (ref in listOfNotNull(item.ref, item.outputRef)) {
                recalls[ref]?.forEach { mark(it, UseSignal.HISTORY_COPY) }
            }
            val recalled = item.ref in refs || item.outputRef in refs
            val marked = item.ref in explicit || item.outputRef in explicit
            // A later successful lookup invalidates the old judgement even after the copy
            // slides out of recent protection. A fresh judgement may supersede that lookup.
            val processedAt = processed[item.ref]
            val done = processedAt != null && !marked && !recalled && listOfNotNull(item.ref, item.outputRef).none { alias ->
                recalls[alias].orEmpty().any { (id, index) ->
                    val pos = position(byId.getValue(id))
                    pos >= processedAt.branch.size || pos == processedAt.branch.lastIndex && index >= processedAt.throughParts
                }
            }
            if (!recalled && !marked && !done) continue
            val source = item.source()
            for (unit in units(source.messageId)) {
                val selected = source.partIndex?.let { it == unit.index } ?: (unit.part is UIMessagePart.Text)
                if (selected && done && !unit.folded && !unit.covered) mark(unit.key, UseSignal.PROCESSED)
                if (selected && marked) mark(unit.key, UseSignal.EXPLICIT)
                if (selected && recalled) mark(unit.key, UseSignal.RECALLED)
            }
        }
    }
    return signals
}

private fun UIMessagePart.Tool.recalledRef(): String? {
    val result = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
    val obj = runCatching { JsonInstant.parseToJsonElement(result) as? JsonObject }.getOrNull() ?: return null
    if (obj["action"] != JsonPrimitive("read")) return null
    return ((obj["call_ref"] ?: obj["ref"]) as? JsonPrimitive)?.content
}

/** Only the dedicated user action opts into attachment omission. Never walk nested tool results. */
internal suspend fun ProtectionWindow.attachmentTargets(
    provider: ProviderSetting?,
    model: Model,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): List<AttachmentSize> {
    val positions = history.active.mapIndexed { i, message -> message.id to i }.toMap()
    val caps = ProviderCapabilities.resolve(provider, model)
    val protected = history.units.filter { it.pinned || it.temporary }.mapTo(mutableSetOf()) { it.messageId }
    return meter.listAttachments(history.modelBranch, provider) { id, index ->
        val message = history.byId.getValue(id)
        val unit = history.units(id)[index]
        allows(unit) && id !in protected && !unit.covered && !message.hasUncommittedParts &&
            (manual == null && message.originalSite == null || history.modelPositions.getValue(id) < current) &&
            message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) && !message.isSynthetic &&
            unit.part.canOmitAttachment(meter.files)
    }.map { item ->
        val part = history.units(item.messageId)[item.partIndex].part
        // Do not substitute file length for OCR, extracted text or visual book cost in an idle preview.
        val converted = part is UIMessagePart.Image && !caps.acceptsImages ||
            part is UIMessagePart.Document && !caps.pdf.accepts(part)
        val net = item.bytes - attachmentMarker(item.label, item.bytes).toByteArray().size
        item.copy(messageIndex = positions.getValue(item.messageId), savedBytes = net.takeIf { !converted && it > 0 })
    }
}
