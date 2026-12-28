package me.rerere.rikkahub.data.repository

import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.ai.context.encodedOriginal
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Same SQLite connection and transaction as the header and node DAOs. There is no format auto-detection. */
internal class OriginalHistory(
    private val database: () -> SupportSQLiteDatabase,
    private val encode: (HistoryOriginal) -> String = HistoryOriginal::encodedOriginal,
) {
    private fun transaction() = database().also { check(it.inTransaction()) }

    fun contains(value: String, conversationId: String? = null): Boolean {
        val filter = if (conversationId == null) "" else " AND conversation_id = ?"
        return transaction().query(
            "SELECT 1 FROM history_original WHERE instr(payload, ?) > 0$filter LIMIT 1",
            listOfNotNull(JsonInstant.encodeToString(value), conversationId).toTypedArray(),
        ).use { it.moveToFirst() }
    }

    /** Read all candidates (including unselected and reserved replies) once. Reject partial history. */
    fun read(id: String): Map<Uuid, Map<Uuid, HistoryCandidate>> {
        val db = transaction()
        val originals = mutableMapOf<String, MutableList<HistoryOriginal>>()
        db.query(
            """SELECT candidate_id, position, id, version, payload FROM history_original
                WHERE conversation_id = ? ORDER BY candidate_id, position""", arrayOf(id),
        ).use { rows ->
            while (rows.moveToNext()) {
                val items = originals.getOrPut(rows.getString(0)) { mutableListOf() }
                check(rows.getInt(1) == items.size) { "Discontinuous original history" }
                val payload = rows.getString(4)
                check(fingerprint(payload) == rows.getString(3)) { "Damaged original" }
                val item = JsonInstant.decodeFromString<HistoryOriginal>(payload)
                check(item.id.toString() == rows.getString(2))
                items.add(item)
            }
        }
        val nodes = mutableMapOf<Uuid, MutableMap<Uuid, HistoryCandidate>>()
        db.query(
            "SELECT node_id, id, question_id, original_count FROM history_candidate WHERE conversation_id = ?",
            arrayOf(id),
        ).use { rows ->
            while (rows.moveToNext()) {
                val node = Uuid.parse(rows.getString(0))
                val candidate = rows.getString(1)
                val items = originals.remove(candidate).orEmpty()
                check(items.size == rows.getInt(3)) { "Incomplete candidate" }
                val record = HistoryCandidate(Uuid.parse(candidate), rows.getString(2)?.let(Uuid::parse), items)
                check(nodes.getOrPut(node) { mutableMapOf() }.put(record.id, record) == null)
            }
        }
        check(originals.isEmpty()) { "Missing candidate for stored originals" }
        return nodes
    }

    /** Only candidate membership lives on message_node. The count guards against stale or truncated tails. */
    fun write(previous: Conversation?, current: Conversation): Set<Uuid> {
        val db = transaction()
        val id = current.id.toString()
        val before = previous?.messageNodes.orEmpty().associateBy { it.id }
        val changed = mutableSetOf<Uuid>()
        for (node in current.messageNodes) {
            val oldNode = before[node.id]
            if (oldNode === node || oldNode?.candidates === node.candidates) continue
            val old = oldNode?.candidates.orEmpty().associateBy { it.id }.toMutableMap()
            for (candidate in requireNotNull(node.candidates)) {
                val baseline = old.remove(candidate.id)
                if (candidate === baseline) continue
                val key = candidate.id.toString()
                val size = candidate.originals.size
                val start = baseline?.originals?.size ?: 0
                if (baseline == null) {
                    db.execSQL(
                        """INSERT INTO history_candidate(conversation_id, id, node_id, question_id, original_count)
                           VALUES(?, ?, ?, ?, ?)""",
                        arrayOf<Any?>(id, key, node.id.toString(), candidate.questionId?.toString(), size),
                    )
                } else {
                    require(candidate.questionId == baseline.questionId && size >= start &&
                        baseline.originals.indices.all { candidate.originals[it] == baseline.originals[it] }) {
                        "An original cannot be replaced or reparented; create another candidate"
                    }
                    if (start == size) continue
                    db.execSQL(
                        """UPDATE history_candidate SET original_count = ?
                           WHERE conversation_id = ? AND id = ? AND node_id = ? AND original_count = ?""",
                        arrayOf<Any>(size, id, key, node.id.toString(), start),
                    )
                    db.checkSingleChange()
                }
                changed.add(node.id)
                for (position in start until size) {
                    val item = candidate.originals[position]
                    val payload = encode(item)
                    db.execSQL(
                        """INSERT INTO history_original(conversation_id, candidate_id, position, id, version, payload)
                           VALUES(?, ?, ?, ?, ?, ?)""",
                        arrayOf<Any>(id, key, position, item.id.toString(), fingerprint(payload), payload),
                    )
                }
            }
            // Removed nodes cascade. Removing just one candidate must not touch its siblings.
            for (removed in old.values) {
                db.execSQL(
                    """DELETE FROM history_candidate
                       WHERE conversation_id = ? AND id = ? AND node_id = ? AND original_count = ?""",
                    arrayOf<Any>(id, removed.id.toString(), node.id.toString(), removed.originals.size),
                )
                db.checkSingleChange()
            }
        }
        return changed
    }

    private fun SupportSQLiteDatabase.checkSingleChange() {
        check(query("SELECT changes()").use { it.moveToFirst() && it.getInt(0) == 1 }) { "Stale candidate baseline" }
    }
}
