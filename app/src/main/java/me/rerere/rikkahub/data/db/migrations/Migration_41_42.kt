package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.context.blockVersion
import me.rerere.rikkahub.data.ai.context.bodySource
import me.rerere.rikkahub.data.ai.context.readContext
import me.rerere.rikkahub.data.ai.context.userOrigin
import me.rerere.rikkahub.data.db.createOriginalHistoryTables
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.OriginalHistory
import me.rerere.rikkahub.data.repository.readNode
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Room owns the transaction. Only the staged factory installs this migration. */
internal class Migration_41_42(private val relocate: (String) -> String) : Migration(41, 42) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.createOriginalHistoryTables()
        db.importHistory(relocate)
        db.execSQL("INSERT OR IGNORE INTO message_fts_pending(conversation_id) SELECT id FROM ConversationEntity")
    }
}

private fun UIMessage.importCandidate(relocate: (String) -> String): HistoryCandidate {
    val document = ImportedMaterial(
        id, role, userOrigin, parts.map { source ->
            val part = source.mapLocalFileUrls(relocate)
            when {
                part is UIMessagePart.Tool -> part.copy(
                    retired = part.retired || !part.isExecuted || part.outcomeUnknown || part.isInterrupted,
                    interactionId = null, executionScope = null, delegation = null,
                )
                part.isAttachmentPart() -> part.restoreAttachment()
                else -> part
            }
        }, createdAt, finishedAt, when (stopReason) {
            AssistantStopReason.RUNNING, AssistantStopReason.AWAITING_APPROVAL -> AssistantStopReason.CANCELLED
            else -> stopReason
        }, executionSegments, legacyModelId, legacyModelSnapshot, usage, generationTimeMs, annotations,
    )
    return HistoryCandidate(id, null, listOf(document), translation = translation)
}

/** Do not carry an old index/version forward as authority over a different original. */
private fun UIMessage.source(index: Int) = if (index == -1) bodySource() else ContextSource(id, index, blockVersion(index))

private fun importContext(raw: String, old: Map<Uuid, UIMessage>, nodes: List<MessageNode>): ConversationContext {
    val state = readContext(raw)
    val rows = nodes.flatMap { node -> node.candidates!!.flatMap { it.originalRows() } }.associateBy { it.id }
    check(rows.keys == old.keys) { "Incomplete history projection" }
    // Room 41 could delete/truncate messages or replace blocks in place. These marks
    // were conditional on identity and version, not foreign keys to the directory.
    fun ContextSource.rebind(): ContextSource? {
        val message = old[messageId] ?: return null
        if (index != -1 && index !in message.parts.indices) return null
        if (message.source(index) != this) return null
        return rows.getValue(messageId).source(index)
    }
    val pins = state.pins.mapNotNullTo(mutableSetOf()) { it.rebind() }
    val omissions = state.omitted.mapNotNullTo(mutableSetOf()) { mark ->
        mark.source.rebind()?.let { mark.copy(source = it) }
    }
    for ((id, message) in old) message.parts.forEachIndexed { index, part ->
        if (part.isAttachmentPart() && part.isOmitted()) {
            val bytes = part.metadata?.get("omitted_bytes")?.jsonPrimitive?.longOrNull ?: 0L
            omissions.add(OmittedBlock(rows.getValue(id).source(index), bytes))
        }
    }
    return ConversationContext(
        policy = state.policy, pins = pins, excludedMessages = state.excludedMessages.intersect(rows.keys),
        agreements = state.agreements, omitted = omissions,
        ignoreSignatures = state.ignoreSignatures.intersect(rows.keys) + old.values.filter { it.ignoreGoogleThoughtSignatures }.map { it.id },
    )
}

// Patch only the binding. In particular do not parse/re-encode credentials, unrelated preferences or damaged config.
private fun invalidateBinding(raw: String): String {
    val config = runCatching { JsonInstant.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return raw
    val acp = config["acp"] as? JsonObject ?: return raw
    val invalid = JsonObject((acp - "binding") + ("needsReset" to JsonPrimitive(true)))
    return JsonObject(config + ("acp" to invalid)).toString()
}

private fun SupportSQLiteDatabase.countNodes() = query("SELECT COUNT(*) FROM message_node").use {
    check(it.moveToFirst())
    it.getInt(0)
}

/** Raw scan, not the UI pager: broken rows and large pages must abort the entire copy. */
private fun SupportSQLiteDatabase.directory(id: String) = query(
    "SELECT id, node_index, messages, select_index FROM message_node WHERE conversation_id = ? ORDER BY node_index", arrayOf(id),
).use { cursor ->
    buildList {
        while (cursor.moveToNext()) add(MessageNodeEntity(
            cursor.getString(0), id, cursor.getInt(1), cursor.getString(2), cursor.getInt(3),
        ))
    }
}

private fun SupportSQLiteDatabase.conversationIds() = query("SELECT id FROM ConversationEntity").use { cursor ->
    buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
}

private fun SupportSQLiteDatabase.importHistory(relocate: (String) -> String) {
    val total = countNodes()
    var seen = 0
    val history = OriginalHistory(database = { this })
    for (id in conversationIds()) {
        val (context, config) = query("SELECT context_state, config FROM ConversationEntity WHERE id = ?", arrayOf(id)).use {
            check(it.moveToFirst())
            it.getString(0) to it.getString(1)
        }
        val messages = mutableMapOf<Uuid, UIMessage>()
        val source = directory(id)
        // Old migrations could leave gaps; ties are ambiguous, gaps are not.
        check(source.zipWithNext().all { (a, b) -> a.nodeIndex < b.nodeIndex })
        val nodes = source.map { entity ->
            val candidates = checkNotNull(decodeNodeMessages(entity)) { "Unreadable legacy message node" }.map { message ->
                check(messages.put(message.id, message) == null) { "Ambiguous legacy message ID" }
                message.importCandidate(relocate)
            }
            MessageNode(id = Uuid.parse(entity.id), candidates = candidates, selectIndex = entity.selectIndex)
        }
        nodes.validateHistory()
        val state = importContext(context, messages, nodes)
        for ((index, node) in nodes.withIndex()) {
            execSQL("UPDATE message_node SET messages = ?, node_index = ? WHERE conversation_id = ? AND id = ?",
                arrayOf<Any>(JsonInstant.encodeToString(node.candidates!!.map { it.id }), index, id, node.id.toString()))
        }
        history.write(null, Conversation.ofId(Uuid.parse(id)).copy(messageNodes = nodes))
        execSQL("UPDATE ConversationEntity SET context_state = ?, config = ? WHERE id = ?",
            arrayOf(JsonInstant.encodeToString(state), invalidateBinding(config), id))
        check(readDirectory(id, history) == nodes) { "Incomplete history conversion" }
        seen += nodes.size
    }
    check(seen == total && total == countNodes())
}

private fun SupportSQLiteDatabase.readDirectory(id: String, history: OriginalHistory): List<MessageNode> {
    val stored = history.read(id)
    val nodes = directory(id).mapIndexed { index, row ->
        row.readNode(index, stored)
    }
    check(stored.size == nodes.size)
    nodes.validateHistory()
    return nodes
}

/** Also validate already-v2 backups; never repair or downgrade their pending operations. */
internal fun SupportSQLiteDatabase.verifyHistory(visit: (String, List<MessageNode>) -> Unit = { _, _ -> }) {
    check(inTransaction())
    check(!query("PRAGMA foreign_key_check").use { it.moveToFirst() })
    val history = OriginalHistory(database = { this })
    val seen = conversationIds().sumOf { id -> readDirectory(id, history).also { visit(id, it) }.size }
    check(seen == countNodes())
}

internal fun decodeNodeMessages(entity: MessageNodeEntity): List<UIMessage>? {
    fun decode(raw: String): List<UIMessage>? = try {
        // UIMessage has a random default id. Missing identity must never turn into a new
        // candidate whose old exclusion or evidence coordinates no longer apply.
        val records = JsonInstant.parseToJsonElement(raw).jsonArray
        require(records.all { entry ->
            val fields = entry.jsonObject
            "id" in fields && "role" in fields && "parts" in fields && fields["isContextCheckpoint"] != JsonPrimitive(true)
        })
        JsonInstant.decodeFromString<List<UIMessage>>(raw)
    } catch (_: IllegalArgumentException) {
        // SerializationException and invalid scalar values (e.g. a malformed message UUID).
        null
    }

    decode(entity.messages)?.let { return it }
    // 旧版本写入的落单代理字符可能吞掉了 JSON 里的引号或反斜杠，正常文本不能拆开。
    val repaired = entity.messages.splitSqliteMergedSurrogates()
    return if (repaired != entity.messages) decode(repaired) else null
}
