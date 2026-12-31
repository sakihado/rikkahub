package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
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

private data class SourceFile(val scope: String?, val path: String)
private data class Page(val source: SourceFile, val start: Int, val end: Int)
private data class ReadInfo(val page: Page, val version: String, val text: String)

private data class FileOp(
    val key: Pair<Uuid, Int>,
    val source: SourceFile,
    val page: Page?,
    val version: String?,
    val text: String?,
    val isRead: Boolean,
    val duplicate: Boolean,
    val historical: Boolean,
    val msgPos: Int,
    val partIndex: Int,
)

private enum class EntityKind(val pathLabels: List<String>, val contentLabels: List<String>) {
    MODULE(listOf("模块", "module", "mod"), listOf("模块", "module")),
    REPORT(listOf("报告", "report"), listOf("报告", "report")),
    CHAPTER(listOf("章节", "章", "chapter", "chap", "ch"), listOf("章节", "章", "chapter")),
    PAGE(listOf("页", "page"), listOf("页", "page")),
    BATCH(listOf("批次", "批", "batch"), listOf("批次", "batch")),
    FILE(listOf("文件", "file"), listOf("文件", "file")),
    VERSION(listOf("版本", "版", "version", "ver"), listOf("版本", "version")),
    PLAN(listOf("方案", "选项", "plan", "option"), listOf("方案", "选项", "plan", "option")),
}

private sealed interface TargetRef {
    data class Path(val value: String) : TargetRef
    data class Token(val value: String) : TargetRef
    data class Numbered(val kind: EntityKind, val number: Int) : TargetRef
}

private fun UIMessagePart.Tool.inputPath(): String? {
    val obj = runCatching { JsonInstant.parseToJsonElement(input) as? JsonObject }.getOrNull() ?: return null
    val path = (obj["path"] as? JsonPrimitive)?.takeIf { it.isString && it.content.startsWith('/') }?.content ?: return null
    return path
}

// The result has the resolved path and actual bounds (a page may have hit the byte limit before `limit`).
// The digest describes just that page, never the rest of the file. Writes and edits are not reads.
private fun UIMessagePart.Tool.readPage(): ReadInfo? {
    if (!recoverable) return null
    val result = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
    val obj = runCatching { JsonInstant.parseToJsonElement(result) as? JsonObject }.getOrNull() ?: return null
    fun field(name: String) = obj[name] as? JsonPrimitive
    val path = field("path")?.takeIf { it.isString && it.content.startsWith('/') }?.content ?: return null
    val start = field("startLine")?.intOrNull ?: return null
    val end = field("endLine")?.intOrNull ?: return null
    val total = field("totalLines")?.intOrNull ?: return null
    val text = field("text")?.takeIf { it.isString }?.content ?: return null
    if ("error" in obj || field("success")?.booleanOrNull == false || start !in 1..end || end > total ||
        field("hasMore")?.booleanOrNull != (end < total)) return null
    return ReadInfo(Page(SourceFile(executionScope, path), start, end), fingerprint("$total:$text"), text)
}

// Conservative retention hints only. Never grant access or infer that a preview is the complete document.
private val clauseSplit = Regex("[。，,;；\\n?？!！]|\\.(?=\\s|$)")
private val negated = Regex("(?:不需|不用|无需|不要|不必|do not|don't|no need)", RegexOption.IGNORE_CASE)
private val fullRead = Regex("通读|全文|整本|逐行|完整阅读|read (?:the )?(?:whole|entire|full)|in full", RegexOption.IGNORE_CASE)
private val compare = Regex("对比|比较|旧稿|版本差异|\\b(?:compare|diff|versions)\\b", RegexOption.IGNORE_CASE)
private val pathRefPattern = Regex("(?<![A-Za-z0-9_.-])(?:/[A-Za-z0-9_./-]+|[A-Za-z0-9_.-]+/[A-Za-z0-9_./-]+|[A-Za-z0-9_-]+\\.[A-Za-z][A-Za-z0-9]{0,7})(?![A-Za-z0-9_.-])")
private val tokenRefPattern = Regex("\\b([A-Za-z][A-Za-z0-9_-]{0,24}?\\d+)\\b")
private val versionTokenPattern = Regex("(?i)^v\\d+$")
private val zhEntityList = Regex(
    "(?:第\\s*)?(模块|报告|章节|章|页|批次|批|文件|版本|版|方案|选项)\\s*#?(\\d+(?:\\s*(?:和|与|及|跟|、|/|以及|到|至|-|~|and|&|to)\\s*(?:第\\s*)?(?:(?:模块|报告|章节|章|页|批次|批|文件|版本|版|方案|选项)\\s*)?#?\\d+)*)"
)
private val zhOrdinalEntityList = Regex(
    "第\\s*(\\d+(?:\\s*(?:和|与|及|、|到|至|-|~)\\s*\\d+)*)\\s*(模块|报告|章节|章|页|批次|批|文件|版本|版|方案|选项)"
)
private val enEntityList = Regex(
    "\\b(modules?|mods?|reports?|chapters?|chaps?|pages?|batch(?:es)?|files?|versions?|vers?|plans?|options?)\\s*#?(\\d+(?:\\s*(?:and|&|to|-|~)\\s*#?\\d+)*)\\b",
    RegexOption.IGNORE_CASE,
)
private val rangeSpanPattern = Regex("(\\d+)\\s*(?:到|至|-|~|\\bto\\b)\\s*#?(\\d+)", RegexOption.IGNORE_CASE)
private val numberPattern = Regex("\\d+")

private val entityByLabel: Map<String, EntityKind> = EntityKind.entries
    .flatMap { kind -> kind.pathLabels.map { it to kind } }
    .toMap()

private fun entityKindOf(raw: String): EntityKind? {
    val key = raw.lowercase()
    return entityByLabel[key] ?: entityByLabel[key.removeSuffix("es")] ?: entityByLabel[key.removeSuffix("s")]
}

private fun expandNumbers(spec: String): List<Int> {
    val result = linkedSetOf<Int>()
    for (match in rangeSpanPattern.findAll(spec)) {
        val a = match.groupValues[1].toIntOrNull() ?: continue
        val b = match.groupValues[2].toIntOrNull() ?: continue
        if (b in a..(a + 16)) {
            for (n in a..b) result += n
        } else {
            result += a
            result += b
        }
    }
    for (match in numberPattern.findAll(spec)) {
        match.value.toIntOrNull()?.let { result += it }
    }
    return result.toList()
}

private fun extractTargets(clause: String): Set<TargetRef> = buildSet {
    val pathSpans = mutableListOf<IntRange>()
    for (match in pathRefPattern.findAll(clause)) {
        val value = match.value.trimEnd('.')
        if (value.isNotEmpty()) {
            add(TargetRef.Path(value))
            pathSpans += match.range
        }
    }
    for (match in zhEntityList.findAll(clause)) {
        val kind = entityKindOf(match.groupValues[1]) ?: continue
        for (n in expandNumbers(match.groupValues[2])) add(TargetRef.Numbered(kind, n))
    }
    for (match in zhOrdinalEntityList.findAll(clause)) {
        val kind = entityKindOf(match.groupValues[2]) ?: continue
        for (n in expandNumbers(match.groupValues[1])) add(TargetRef.Numbered(kind, n))
    }
    for (match in enEntityList.findAll(clause)) {
        val kind = entityKindOf(match.groupValues[1]) ?: continue
        for (n in expandNumbers(match.groupValues[2])) add(TargetRef.Numbered(kind, n))
    }
    for (match in tokenRefPattern.findAll(clause)) {
        if (pathSpans.any { match.range.first in it && match.range.last in it }) continue
        add(TargetRef.Token(match.groupValues[1]))
    }
}

private class CompiledTarget(val ref: TargetRef) {
    private val pathPatterns: List<Regex> = when (ref) {
        is TargetRef.Path -> emptyList()
        is TargetRef.Token -> listOf(
            Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(ref.value)}(?![A-Za-z0-9])")
        )
        is TargetRef.Numbered -> ref.kind.pathLabels.map { label ->
            Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(label)}[_\\s#-]*${ref.number}(?![0-9])")
        }
    }
    private val contentPatterns: List<Regex> = when (ref) {
        is TargetRef.Path -> emptyList()
        is TargetRef.Token -> if (versionTokenPattern.matches(ref.value)) {
            listOf(Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(ref.value)}(?![A-Za-z0-9])"))
        } else emptyList()
        is TargetRef.Numbered -> ref.kind.contentLabels.map { label ->
            Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(label)}\\s*[=:#：]\\s*${ref.number}(?![0-9])")
        }
    }

    fun matches(source: SourceFile, texts: List<String>, multiVersion: Boolean): Boolean = when (ref) {
        is TargetRef.Path -> if (ref.value.startsWith('/')) {
            source.path == ref.value
        } else {
            source.path.endsWith("/${ref.value}", ignoreCase = true) ||
                source.path.equals(ref.value, ignoreCase = true)
        }
        is TargetRef.Token -> {
            val fileName = source.path.substringAfterLast('/')
            val stem = fileName.substringBeforeLast('.')
            fileName.equals(ref.value, ignoreCase = true) ||
                stem.equals(ref.value, ignoreCase = true) ||
                pathPatterns.any { it.containsMatchIn(source.path) } ||
                multiVersion && contentPatterns.any { regex -> texts.any(regex::containsMatchIn) }
        }
        is TargetRef.Numbered -> {
            pathPatterns.any { it.containsMatchIn(source.path) } ||
                contentPatterns.any { regex -> texts.any(regex::containsMatchIn) }
        }
    }
}

private fun resolveMatchedSources(
    targets: Set<TargetRef>,
    bySource: Map<SourceFile, List<FileOp>>,
    preferredSources: Set<SourceFile>,
): Set<SourceFile> {
    if (targets.isEmpty() || bySource.isEmpty()) return emptySet()
    val compiled = targets.map(::CompiledTarget)
    val matched = mutableListOf<SourceFile>()
    for ((source, ops) in bySource) {
        val texts = ops.mapNotNull { it.text }
        val multi = source in preferredSources
        if (compiled.any { it.matches(source, texts, multi) }) matched += source
    }
    if (matched.size <= 1) return matched.toSet()
    // Disambiguate same-path files from distinct execution scopes: prefer a scope with
    // active multi-version/edit evidence, otherwise the most recently accessed scope.
    return matched.groupBy { it.path }.values.mapTo(mutableSetOf()) { samePath ->
        if (samePath.size == 1) samePath.single() else samePath.maxWith(
            compareBy<SourceFile>({ it in preferredSources }, { source ->
                bySource.getValue(source).maxOf { it.msgPos.toLong() * 1_000_000L + it.partIndex }
            })
        )
    }
}

private fun contiguousPageKeys(ops: List<FileOp>): Set<Pair<Uuid, Int>> {
    val reads = ops.filter { it.isRead && !it.duplicate && it.page != null }.sortedBy { it.page!!.start }
    if (reads.size < 2) return emptySet()
    val result = mutableSetOf<Pair<Uuid, Int>>()
    var group = mutableListOf(reads.first())
    var distinctRanges = mutableSetOf(reads.first().page!!.start to reads.first().page!!.end)
    var maxEnd = reads.first().page!!.end
    fun flush() {
        if (distinctRanges.size >= 2) group.forEach { result += it.key }
    }
    for (i in 1 until reads.size) {
        val op = reads[i]
        val page = op.page!!
        if (page.start <= maxEnd + 1) {
            group += op
            distinctRanges += page.start to page.end
            if (page.end > maxEnd) maxEnd = page.end
        } else {
            flush()
            group = mutableListOf(op)
            distinctRanges = mutableSetOf(page.start to page.end)
            maxEnd = page.end
        }
    }
    flush()
    return result
}

/** Scope comparison and full-read hints to concrete targets, same-source versions, or contiguous pages. */
private fun ContextHistory.applyReadingIntents(
    compareClauses: List<Set<TargetRef>>,
    readClauses: List<Set<TargetRef>>,
    fileOps: List<FileOp>,
    mark: (Pair<Uuid, Int>, UseSignal) -> Unit,
) {
    val activeOps = fileOps.filterNot { it.historical }
    if (activeOps.isEmpty()) return
    val bySource = activeOps.groupBy { it.source }
    val multiVersionPages = activeOps.mapNotNull { op -> op.page?.let { it to op.version } }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.filterNotNull().toSet().size > 1 }
        .keys
    val multiVersionSources = multiVersionPages.mapTo(mutableSetOf()) { it.source }
    val readAndEditedSources = bySource.filterValues { ops ->
        ops.any { it.isRead && it.page != null } && ops.any { !it.isRead }
    }.keys
    val comparedEvidenceSources = multiVersionSources + readAndEditedSources
    val currentStart = modelBranch.questionStart
    val currentTurnSources = activeOps.filter { it.msgPos >= currentStart }.mapTo(mutableSetOf()) { it.source }
    val implicitSources = if (currentTurnSources.isNotEmpty()) {
        currentTurnSources
    } else {
        val prevStart = modelBranch.take(currentStart).indexOfLast { it.startsTurn }
        if (prevStart >= 0) {
            activeOps.filter { it.msgPos in prevStart until currentStart }.mapTo(mutableSetOf()) { it.source }
        } else emptySet()
    }

    for (targets in compareClauses) {
        if (targets.isNotEmpty()) {
            val matched = resolveMatchedSources(targets, bySource, comparedEvidenceSources)
            for (source in matched) {
                for (op in bySource.getValue(source)) {
                    if (!op.duplicate) mark(op.key, UseSignal.COMPARISON)
                }
            }
        } else {
            for (source in implicitSources) {
                if (source !in comparedEvidenceSources) continue
                for (op in bySource.getValue(source)) {
                    if (op.duplicate) continue
                    if (!op.isRead || op.page in multiVersionPages || source in readAndEditedSources) {
                        mark(op.key, UseSignal.COMPARISON)
                    }
                }
            }
        }
    }

    for (targets in readClauses) {
        if (targets.isNotEmpty()) {
            val matched = resolveMatchedSources(targets, bySource, comparedEvidenceSources)
            for (source in matched) {
                for (op in bySource.getValue(source)) {
                    if (op.isRead && !op.duplicate) mark(op.key, UseSignal.FULL_READ)
                }
            }
        } else {
            for (source in implicitSources) {
                for (key in contiguousPageKeys(bySource.getValue(source))) {
                    mark(key, UseSignal.FULL_READ)
                }
            }
        }
    }
}

internal fun ContextHistory.useSignals(
    recent: Set<BatchKey>,
): Map<Pair<Uuid, Int>, Set<UseSignal>> {
    val explicit = work.active
    val processed = work.processed
    val instructions = clauseSplit.split(questionText).map(String::trim).filter {
        it.isNotEmpty() && !negated.containsMatchIn(it)
    }
    val compareClauses = instructions.filter(compare::containsMatchIn).map(::extractTargets)
    val readClauses = instructions.filter(fullRead::containsMatchIn).map(::extractTargets)
    val end = work.phaseEnd
    fun ContextUnit.historical() = end != null && (position(byId.getValue(messageId)) < end.branch.lastIndex ||
        messageId == end.branch.last() && index < end.throughParts)
    val seen = mutableMapOf<Page, MutableSet<String>>()
    val refs = mutableSetOf<String>()
    val recalls = mutableMapOf<String, MutableList<Pair<Uuid, Int>>>()
    val signals = mutableMapOf<Pair<Uuid, Int>, MutableSet<UseSignal>>()
    val fileOps = mutableListOf<FileOp>()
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
        val msgPos = modelPositions[unit.messageId] ?: position(message)
        if (tool.toolName in setOf("workspace_write_file", "workspace_edit_file")) {
            if (recentUse) mark(key, UseSignal.RECENT_ACCESS)
            val path = tool.inputPath()
            if (path != null) {
                fileOps += FileOp(key, SourceFile(tool.executionScope, path), null, null, null,
                    isRead = false, duplicate = false, historical = isHistorical, msgPos = msgPos, partIndex = unit.index)
            }
            continue
        }
        if (tool.toolName != "workspace_read_file") continue
        if (unit.representation == Representation.PREVIEW) {
            val path = tool.inputPath()
            if (path != null) {
                fileOps += FileOp(key, SourceFile(tool.executionScope, path), null, null, null,
                    isRead = true, duplicate = false, historical = isHistorical, msgPos = msgPos, partIndex = unit.index)
            }
            continue
        }
        val read = tool.readPage() ?: continue
        val versions = seen.getOrPut(read.page) { mutableSetOf() }
        val isDuplicate = !versions.add(read.version)
        if (isDuplicate) mark(key, UseSignal.DUPLICATE)
        if (versions.size > 1) mark(key, UseSignal.SUPERSEDED)
        if (recentUse) mark(key, UseSignal.RECENT_ACCESS)
        fileOps += FileOp(key, read.page.source, read.page, read.version, read.text,
            isRead = true, duplicate = isDuplicate, historical = isHistorical, msgPos = msgPos, partIndex = unit.index)
    }
    if ((compareClauses.isNotEmpty() || readClauses.isNotEmpty()) && fileOps.isNotEmpty()) {
        applyReadingIntents(compareClauses, readClauses, fileOps, ::mark)
    }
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
