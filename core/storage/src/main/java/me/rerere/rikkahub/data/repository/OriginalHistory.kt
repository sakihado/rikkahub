package me.rerere.rikkahub.data.repository

import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.db.migrations.verifyHistory
import me.rerere.rikkahub.data.model.forEachStoredParts
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.PendingSupplement
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.ai.context.encodedOriginal
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

/** Same SQLite connection and transaction as the header and node DAOs. There is no format auto-detection. */
internal class OriginalHistory(
    private val database: () -> SupportSQLiteDatabase,
    private val encode: (HistoryOriginal) -> String = HistoryOriginal::encodedOriginal,
) {
    private fun transaction() = database().also { check(it.inTransaction()) }

    /** On-demand reconciliation. The same candidate may be present in forks: bind both
     * the original identity and the receiving database row. Text matches alone prove nothing. */
    fun assignments(calls: Set<Uuid>): List<InputOrigin.Assignment> = calls.chunked(500).flatMap { batch ->
        openings("candidate_id IN (${batch.joinToString { "?" }})", batch.map(Uuid::toString)) { id, input ->
            input.receiptIn(id) as? InputOrigin.Assignment
        }
    }

    /** A worker can locate a recorded report after the grant has gone. Only return the
     * corresponding coordinates, not the sender's answer, context or other orders. */
    fun reports(orders: Set<InputOrigin.Assignment>): List<InputOrigin.Report> =
        orders.groupBy { it.sender to it.receiver }.keys.flatMap { (sender, receiver) ->
            // Use the sender index. The receiver ID is just a prefilter on input rows.
            openings("conversation_id = ? AND instr(payload, ?) > 0",
                listOf(sender.toString(), receiver.toString())) { id, input ->
                val report = input.receiptIn(id) as? InputOrigin.Report
                report?.takeIf { it.assignment in orders }
            }
        }

    private fun <T : Any> openings(
        where: String, args: List<String>, select: (Uuid, HistoryInput) -> T?,
    ): List<T> = transaction().query(
        """SELECT conversation_id, candidate_id, version, payload FROM history_original
            WHERE position = 0 AND id = candidate_id AND $where""", args.toTypedArray(),
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val payload = rows.getString(3)
                if (fingerprint(payload) != rows.getString(2)) continue
                val input = JsonInstant.decodeFromString<HistoryOriginal>(payload) as? HistoryInput ?: continue
                if (input.id.toString() != rows.getString(1)) continue
                select(Uuid.parse(rows.getString(0)), input)?.let(::add)
            }
        }
    }

    fun queued(id: String): List<QueuedInput> = transaction().query(
        "SELECT item_id, payload FROM conversation_queue WHERE conversation_id = ? ORDER BY sequence", arrayOf(id),
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val entry = JsonInstant.decodeFromString<QueuedInput>(rows.getString(1))
                check(entry.id.toString() == rows.getString(0)) { "Invalid queued identity" }
                add(entry)
            }
        }
    }

    fun changeQueue(id: String, previous: QueuedInput?, next: QueuedInput?, handoff: Boolean = false) {
        val db = transaction()
        val encoded = next?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() }
        if (previous == null) {
            db.execSQL("INSERT INTO conversation_queue(conversation_id, item_id, payload) VALUES(?, ?, ?)",
                arrayOf(id, checkNotNull(next).id.toString(), encoded))
            return
        }
        val key = previous.id.toString()
        val sql = if (handoff) "SELECT payload FROM conversation_queue WHERE conversation_id = ? ORDER BY sequence LIMIT 1"
            else "SELECT payload FROM conversation_queue WHERE conversation_id = ? AND item_id = ?"
        db.query(sql, if (handoff) arrayOf(id) else arrayOf(id, key)).use { rows ->
            check(rows.moveToFirst() && JsonInstant.decodeFromString<QueuedInput>(rows.getString(0)) == previous) {
                "Queued input changed before commit"
            }
        }
        if (next == null) {
            db.execSQL("DELETE FROM conversation_queue WHERE conversation_id = ? AND item_id = ?", arrayOf(id, key))
        } else {
            check(next.id == previous.id)
            db.execSQL("UPDATE conversation_queue SET payload = ? WHERE conversation_id = ? AND item_id = ?",
                arrayOf(encoded, id, key))
        }
    }

    /** A literal match is sufficient to retain. Absence is not proof when a payload was
     * truncated or a candidate disappeared. Verify at most once per sweep, not once per file.
     * Let an unreadable row abort the negative answer; the journal will defer reclamation. */
    fun referencedUploads(urls: Set<String>): Set<String> {
        val found = urls.filterTo(mutableSetOf()) { contains(it) }
        if (found.size == urls.size) return found
        transaction().verifyHistory { id, nodes ->
            for (node in nodes) node.forEachStoredParts { it.localFileUrls().filterTo(found, urls::contains) }
            for (entry in queued(id)) entry.parts.localFileUrls().filterTo(found, urls::contains)
        }
        return found
    }

    fun contains(value: String, conversationId: String? = null): Boolean {
        val filter = if (conversationId == null) "" else " AND conversation_id = ?"
        val args = listOfNotNull(JsonInstant.encodeToString(value), conversationId).toTypedArray()
        if (conversationId == null && transaction().query(
                "SELECT 1 FROM conversation_queue WHERE instr(payload, ?) > 0 LIMIT 1", args,
            ).use { it.moveToFirst() }) return true
        return transaction().query(
            "SELECT 1 FROM history_original WHERE instr(payload, ?) > 0$filter LIMIT 1", args,
        ).use { it.moveToFirst() } || transaction().query(
            "SELECT 1 FROM history_candidate WHERE instr(pending, ?) > 0$filter LIMIT 1", args,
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
            "SELECT node_id, id, question_id, original_count, pending FROM history_candidate WHERE conversation_id = ?",
            arrayOf(id),
        ).use { rows ->
            while (rows.moveToNext()) {
                val node = Uuid.parse(rows.getString(0))
                val candidate = rows.getString(1)
                val items = originals.remove(candidate).orEmpty()
                check(items.size == rows.getInt(3)) { "Incomplete candidate" }
                val column = rows.getString(4)
                val metadata = if (column.startsWith('[')) CandidateState(JsonInstant.decodeFromString(column), null, false)
                    else JsonInstant.decodeFromString<CandidateState>(column)
                val record = HistoryCandidate(
                    Uuid.parse(candidate), rows.getString(2)?.let(Uuid::parse), items,
                    metadata.pending, metadata.translation, metadata.questionRemoved,
                )
                check(nodes.getOrPut(node) { mutableMapOf() }.put(record.id, record) == null)
            }
        }
        check(originals.isEmpty()) { "Missing candidate for stored originals" }
        return nodes
    }

    /** Run before changing nodes: a cascade would release IDs and bypass the candidate tail guard. */
    fun validateDirectoryAndRemoveCandidates(previous: Conversation, current: Conversation, writes: ConversationNodeWrites) {
        // A tail append alone never touches the directory. Its original_count guard remains in write().
        if (writes.inserts.isEmpty() && writes.updates.isEmpty() && writes.removedNodeIds.isEmpty()) return
        val db = transaction()
        db.checkStoredDirectory(previous)

        val owners = mutableMapOf<Uuid, Uuid>()
        for (node in current.messageNodes) {
            for (candidate in requireNotNull(node.candidates)) owners[candidate.id] = node.id
        }
        val removed = mutableListOf<Pair<Uuid, HistoryCandidate>>()
        for (node in previous.messageNodes) {
            for (candidate in requireNotNull(node.candidates)) {
                val owner = owners[candidate.id]
                require(owner == null || owner == node.id) { "Cannot move a confirmed candidate to another node" }
                if (owner == null) removed.add(node.id to candidate)
            }
        }
        if (removed.isEmpty()) return

        // Retained prefixes are immutable. Even an original about to be deleted cannot acquire a new owner.
        val removedIds = mutableSetOf<Uuid>()
        for ((_, candidate) in removed) candidate.originals.mapTo(removedIds) { it.id }
        if (removedIds.isNotEmpty()) {
            for (node in current.messageNodes) {
                for (candidate in requireNotNull(node.candidates)) {
                    require(candidate.originals.none { it.id in removedIds }) { "Cannot reassign a stored original" }
                }
            }
        }
        // Guard the same baseline whether removing one sibling or its entire node.
        for ((nodeId, candidate) in removed) {
            db.execSQL(
                """DELETE FROM history_candidate
                   WHERE conversation_id = ? AND id = ? AND node_id = ? AND original_count = ? AND pending = ?""",
                arrayOf<Any>(previous.id.toString(), candidate.id.toString(), nodeId.toString(), candidate.originals.size, candidate.inbox()),
            )
            db.checkSingleChange()
        }
    }

    /** Compare ordered identities and selection in the write transaction, without loading any original payloads. */
    private fun SupportSQLiteDatabase.checkStoredDirectory(previous: Conversation) {
        query(
            """SELECT id, node_index, select_index, messages FROM message_node
               WHERE conversation_id = ? ORDER BY node_index""", arrayOf(previous.id.toString()),
        ).use { rows ->
            previous.messageNodes.forEachIndexed { index, node ->
                check(rows.moveToNext() && rows.getString(0) == node.id.toString() && rows.getInt(1) == index) {
                    "Stale node directory"
                }
                val stored = JsonInstant.decodeFromString<List<Uuid>>(rows.getString(3))
                check(rows.getInt(2) == node.selectIndex && stored == requireNotNull(node.candidates).map { it.id }) {
                    "Stale candidate directory"
                }
            }
            check(!rows.moveToNext()) { "Stale node directory" }
        }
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
            val old = oldNode?.candidates.orEmpty().associateBy { it.id }
            for (candidate in requireNotNull(node.candidates)) {
                val baseline = old[candidate.id]
                if (candidate === baseline) continue
                val key = candidate.id.toString()
                val size = candidate.originals.size
                val start = baseline?.originals?.size ?: 0
                if (baseline == null) {
                    db.execSQL(
                        """INSERT INTO history_candidate(conversation_id, id, node_id, question_id, original_count, pending)
                           VALUES(?, ?, ?, ?, ?, ?)""",
                        arrayOf<Any?>(id, key, node.id.toString(), candidate.questionId?.toString(), size, candidate.inbox()),
                    )
                } else {
                    require(candidate.questionId == baseline.questionId && size >= start &&
                        baseline.originals.indices.all { candidate.originals[it] == baseline.originals[it] }) {
                        "An original cannot be replaced or reparented; create another candidate"
                    }
                    if (start == size && baseline.state() == candidate.state()) continue
                    db.execSQL(
                        """UPDATE history_candidate SET original_count = ?, pending = ?
                           WHERE conversation_id = ? AND id = ? AND node_id = ? AND original_count = ? AND pending = ?""",
                        arrayOf<Any>(size, candidate.inbox(), id, key, node.id.toString(), start, baseline.inbox()),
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
        }
        return changed
    }

    @Serializable
    private data class CandidateState(
        val pending: List<PendingSupplement>,
        val translation: String?,
        val questionRemoved: Boolean,
    )

    private fun HistoryCandidate.state() = CandidateState(pending, translation, questionRemoved)
    // Preserve the H01 empty/default encoding, including for the compare-and-set guard.
    private fun HistoryCandidate.inbox() = (if (translation == null && !questionRemoved) JsonInstant.encodeToString(pending)
        else JsonInstant.encodeToString(state())).replaceLoneSurrogates()

    private fun SupportSQLiteDatabase.checkSingleChange() {
        check(query("SELECT changes()").use { it.moveToFirst() && it.getInt(0) == 1 }) { "Stale candidate baseline" }
    }
}
