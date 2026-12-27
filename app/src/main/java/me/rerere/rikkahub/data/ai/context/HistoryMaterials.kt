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
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.listAttachments
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.transformers.attachmentMarker
import me.rerere.rikkahub.data.model.canOmitAttachment
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Priority, not a persistent judgement about the resource. Only compare pages actually present here. */
internal enum class MaterialUse { DUPLICATE, SUPERSEDED, HISTORICAL, ORDINARY, ACTIVE }

private data class Page(val scope: String?, val path: String, val start: Int, val end: Int)

// The result has the resolved path and actual bounds (a page may have hit the byte limit before `limit`).
// The digest describes just that page, never the rest of the file. Writes and edits are not reads.
private fun UIMessagePart.Tool.readPage(): Pair<Page, String>? {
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
    return Page(executionScope, path, start, end) to fingerprint("$total:$text")
}

// Conservative retention hints only. Never grant access or infer that a preview is the complete document.
private val fullRead = Regex("通读|全文|整本|逐行|完整阅读|read (?:the )?(?:whole|entire|full)|in full", RegexOption.IGNORE_CASE)
private val compare = Regex("对比|比较|旧稿|版本差异|\\b(?:compare|diff|versions)\\b", RegexOption.IGNORE_CASE)

internal fun ContextHistory.materialUses(recent: Set<BatchKey> = emptySet(), explicit: Set<String> = work.active): Map<Pair<Uuid, Int>, MaterialUse> {
    val task = modelBranch.lastOrNull { it.role == MessageRole.USER }?.bodyText.orEmpty()
    val instructions = task.split('。', '，', ',', ';', '；', '\n').filterNot {
        Regex("(?:不需|不用|无需|不要|不必|do not|don't|no need)", RegexOption.IGNORE_CASE).containsMatchIn(it)
    }
    val comparing = instructions.any(compare::containsMatchIn)
    val preserve = instructions.any(fullRead::containsMatchIn) || comparing
    val end = work.phaseEnd
    fun ContextUnit.historical() = end != null && (position(byId.getValue(messageId)) < end.branch.lastIndex ||
        messageId == end.branch.last() && index < end.throughParts)
    val seen = mutableMapOf<Page, MutableSet<String>>()
    val refs = explicit.toMutableSet()
    val recalls = mutableMapOf<String, MutableList<Pair<Uuid, Int>>>()
    return buildMap {
        for (unit in units.asReversed()) {
            // A text handoff cannot replace an attachment the compressor did not see. This is
            // selection policy for new plans, not a reinterpretation of existing covered slices.
            if (unit.part.isAttachmentPart() && !unit.part.isOmitted() && !unit.covered) {
                put(unit.messageId to unit.index, MaterialUse.ACTIVE)
                continue
            }
            val key = unit.messageId to unit.index
            if (unit.historical()) put(key, MaterialUse.HISTORICAL)
            if (unit.covered || unit.representation == Representation.REFERENCE) continue
            val tool = unit.part as? UIMessagePart.Tool ?: continue
            val message = byId.getValue(unit.messageId)
            if (message.isSynthetic || unit.index >= (message.committedPartCount ?: message.parts.size)) continue
            val recentUse = !unit.historical() && unit.batch in recent && tool.isLocallyOwned &&
                tool.executionScope != null && tool.finishedAt != null && !tool.lacksFinalResult
            if (tool.toolName == "conversation_history") {
                // A successful recent read is only a hint. Do not promote the copied page or persist it as a note.
                tool.recalledRef()?.let { ref ->
                    recalls.getOrPut(ref) { mutableListOf() }.add(key)
                    if (recentUse) refs.add(ref)
                }
            }
            if ((comparing || recentUse) && tool.toolName in setOf("workspace_write_file", "workspace_edit_file")) {
                put(key, MaterialUse.ACTIVE)
            }
            if (tool.toolName != "workspace_read_file") continue
            val read = if (unit.representation == Representation.PREVIEW) null else tool.readPage()
            if (read == null) {
                if (preserve) put(unit.messageId to unit.index, MaterialUse.ACTIVE)
                continue
            }
            val (page, version) = read
            val versions = seen.getOrPut(page) { mutableSetOf() }
            val use = when {
                !versions.add(version) -> MaterialUse.DUPLICATE
                preserve -> MaterialUse.ACTIVE
                versions.size > 1 -> MaterialUse.SUPERSEDED
                recentUse -> MaterialUse.ACTIVE
                unit.historical() -> MaterialUse.HISTORICAL
                else -> MaterialUse.ORDINARY
            }
            put(key, use)
        }
        if (refs.isNotEmpty() || recalls.isNotEmpty()) {
            // The alias, not an occurrence of similar text or a matching path, identifies the original.
            for (item in modelBranch.evidence(textParts = (refs + recalls.keys).any { it.startsWith("p:") })) {
                for (ref in listOfNotNull(item.ref, item.outputRef)) {
                    recalls[ref]?.forEach { put(it, MaterialUse.HISTORICAL) }
                }
                if (item.ref !in refs && item.outputRef !in refs) continue
                val source = item.source()
                for (unit in units(source.messageId)) {
                    val selected = source.partIndex?.let { it == unit.index } ?: (unit.part is UIMessagePart.Text)
                    if (selected) put(unit.messageId to unit.index, MaterialUse.ACTIVE)
                }
            }
        }
    }
}

private fun UIMessagePart.Tool.recalledRef(): String? {
    val result = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
    val obj = runCatching { JsonInstant.parseToJsonElement(result) as? JsonObject }.getOrNull() ?: return null
    if (obj["action"] != JsonPrimitive("read")) return null
    return ((obj["call_ref"] ?: obj["ref"]) as? JsonPrimitive)?.content
}

/** Only the dedicated user action opts into attachment omission. Never walk nested tool results. */
internal suspend fun ProtectionWindow.attachmentTargets(provider: ProviderSetting?, model: Model): List<AttachmentSize> {
    val positions = history.active.mapIndexed { i, message -> message.id to i }.toMap()
    val caps = ProviderCapabilities.resolve(provider, model)
    val protected = history.units.filter { it.pinned || it.temporary }.mapTo(mutableSetOf()) { it.messageId }
    return history.modelBranch.listAttachments(provider, AndroidRequestFiles) { id, index ->
        val message = history.byId.getValue(id)
        val unit = history.units(id)[index]
        allows(unit) && id !in protected && !unit.covered && !message.hasUncommittedParts &&
            (manual == null || history.modelPositions.getValue(id) < current) &&
            message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) && !message.isSynthetic &&
            unit.part.canOmitAttachment()
    }.map { item ->
        val part = history.units(item.messageId)[item.partIndex].part
        // Do not substitute file length for OCR, extracted text or visual book cost in an idle preview.
        val converted = part is UIMessagePart.Image && !caps.acceptsImages ||
            part is UIMessagePart.Document && !caps.pdf.accepts(part)
        val net = item.bytes - attachmentMarker(item.label, item.bytes).toByteArray().size
        item.copy(messageIndex = positions.getValue(item.messageId), savedBytes = net.takeIf { !converted && it > 0 })
    }
}
