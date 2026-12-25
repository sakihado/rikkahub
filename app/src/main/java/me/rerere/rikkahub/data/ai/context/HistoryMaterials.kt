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
import me.rerere.ai.util.listAttachments
import me.rerere.rikkahub.data.ai.transformers.attachmentMarker
import me.rerere.rikkahub.data.model.canOmitAttachment
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Priority, not a persistent judgement about the resource. Only compare pages actually present here. */
internal enum class MaterialUse { DUPLICATE, SUPERSEDED, ORDINARY, ACTIVE }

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

internal fun ContextHistory.materialUses(): Map<Pair<Uuid, Int>, MaterialUse> {
    val task = modelBranch.lastOrNull { it.role == MessageRole.USER }?.bodyText.orEmpty()
    val comparing = compare.containsMatchIn(task)
    val preserve = fullRead.containsMatchIn(task) || comparing
    val seen = mutableMapOf<Page, MutableSet<String>>()
    return buildMap {
        for (unit in units.asReversed()) {
            // A text handoff cannot replace an attachment the compressor did not see. This is
            // selection policy for new plans, not a reinterpretation of existing covered slices.
            if (unit.part.isAttachmentPart() && !unit.part.isOmitted() && !unit.covered) {
                put(unit.messageId to unit.index, MaterialUse.ACTIVE)
                continue
            }
            if (unit.covered || unit.representation == Representation.REFERENCE) continue
            val tool = unit.part as? UIMessagePart.Tool ?: continue
            val message = byId.getValue(unit.messageId)
            if (message.isSynthetic || unit.index >= (message.committedPartCount ?: message.parts.size)) continue
            if (comparing && (tool.toolName == "workspace_write_file" || tool.toolName == "workspace_edit_file")) {
                put(unit.messageId to unit.index, MaterialUse.ACTIVE)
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
                else -> MaterialUse.ORDINARY
            }
            put(unit.messageId to unit.index, use)
        }
    }
}

/** Only the dedicated user action opts into attachment omission. Never walk nested tool results. */
internal suspend fun ProtectionWindow.attachmentTargets(provider: ProviderSetting?, model: Model): List<AttachmentSize> {
    val positions = history.active.mapIndexed { i, message -> message.id to i }.toMap()
    val caps = ProviderCapabilities.resolve(provider, model)
    val protected = history.units.filter { it.pinned || it.temporary }.mapTo(mutableSetOf()) { it.messageId }
    return history.modelBranch.listAttachments(provider) { id, index ->
        val message = history.byId.getValue(id)
        val unit = history.units(id)[index]
        id !in kept && id !in protected && !unit.covered && !message.hasUncommittedParts &&
            message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) && !message.isSynthetic &&
            unit.part.canOmitAttachment()
    }.map { item ->
        val part = history.units(item.messageId)[item.partIndex].part
        // Do not substitute file length for OCR, extracted text or visual book cost in an idle preview.
        val converted = part is UIMessagePart.Image && !caps.acceptsImages || part is UIMessagePart.Document &&
            (caps.pdf == ProviderCapabilities.Pdf.TEXT ||
                !(part.mime.equals("application/pdf", true) || part.fileName.endsWith(".pdf", true)))
        val net = item.bytes - attachmentMarker(item.label, item.bytes).toByteArray().size
        item.copy(messageIndex = positions.getValue(item.messageId), savedBytes = net.takeIf { !converted && it > 0 })
    }
}
