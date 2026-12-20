package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.CoveredMessage
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

/** One-time extraction only. Without this a v35 handoff would decode as a real user instruction. */
class Migration_35_36 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        val ids = db.query(
            """SELECT DISTINCT conversation_id FROM message_node
               WHERE instr(messages, '"isContextCheckpoint":true') OR instr(messages, '"trimmed":true')""",
        ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
        for (id in ids) {
            val conversion = try {
                val result = ContextExtraction()
                db.query(
                    "SELECT id, messages, select_index FROM message_node WHERE conversation_id=? ORDER BY node_index",
                    arrayOf(id),
                ).use { rows ->
                    while (rows.moveToNext()) result.accept(rows.getString(0), rows.getString(1), rows.getInt(2))
                }
                result
            } catch (e: Exception) {
                Log.w("Migration_35_36", "Leaving unreadable conversation $id intact", e)
                continue
            }
            db.execSQL(
                "UPDATE ConversationEntity SET context_state=? WHERE id=?",
                arrayOf(JsonInstant.encodeToString(conversion.state()).replaceLoneSurrogates(), id),
            )
            for ((node, content) in conversion.updates) {
                if (content == null) db.execSQL("DELETE FROM message_node WHERE id=?", arrayOf(node))
                else db.execSQL("UPDATE message_node SET messages=? WHERE id=?", arrayOf(content, node))
            }
        }
    }
}

/** Preserve unknown provider fields. Stage only changed nodes, never re-encode the whole transcript. */
internal class ContextExtraction {
    private val range = mutableListOf<CoveredMessage>()
    private val checkpoints = mutableListOf<ContextCheckpoint>()
    private val trims = mutableSetOf<TrimmedOutput>()
    val updates = mutableMapOf<String, String?>()

    fun state() = ConversationContext(checkpoints = checkpoints, trimmed = trims)

    fun accept(node: String, json: String, selected: Int) {
        val messages = JsonInstant.parseToJsonElement(json).jsonArray
        val current = messages[selected].jsonObject
        val parts = current.getValue("parts").jsonArray
        if (messages.size == 1 && current["isContextCheckpoint"]?.jsonPrimitive?.booleanOrNull == true) {
            val text = parts.joinToString("\n") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
            require(text.isNotBlank() && range.isNotEmpty())
            checkpoints += ContextCheckpoint(parentId = checkpoints.lastOrNull()?.id, covered = range.toList(), handoff = text)
            range.clear()
            updates[node] = null
            return
        }
        range += CoveredMessage(Uuid.parse(current.getValue("id").jsonPrimitive.content), parts.size)
        if (!json.contains("\"trimmed\":true")) return
        val before = trims.size
        val cleaned = messages.map { entry ->
            val message = entry.jsonObject
            val id = Uuid.parse(message.getValue("id").jsonPrimitive.content)
            val clean = message.getValue("parts").jsonArray.mapIndexed { index, element ->
                val part = element.jsonObject
                val metadata = part["metadata"] as? JsonObject ?: return@mapIndexed element
                if (metadata["trimmed"]?.jsonPrimitive?.booleanOrNull != true) return@mapIndexed element
                val call = part["toolCallId"]?.jsonPrimitive?.content ?: return@mapIndexed element
                trims += TrimmedOutput(id, call, index, metadata["trimmed_bytes"]?.jsonPrimitive?.longOrNull ?: 0L)
                JsonObject(part + ("metadata" to JsonObject(metadata - "trimmed" - "trimmed_bytes")))
            }
            JsonObject(message + ("parts" to JsonArray(clean)))
        }
        if (trims.size > before) updates[node] = JsonArray(cleaned).toString().replaceLoneSurrogates()
    }
}
