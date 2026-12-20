package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.uuid.Uuid

/** Only structured events ever reach disk. Coalesce bursts and serialize deletion with writes. */
internal class DiagnosticJournal(private val scope: CoroutineScope, directory: () -> File) {
    private val dir by lazy(directory)
    private val pending = linkedMapOf<Uuid, () -> List<DebugTraceEvent>?>()
    private var writing = false

    private fun file(id: Uuid) = File(dir, "$id.events")

    suspend fun load(id: Uuid): List<DebugTraceEvent> = withContext(Dispatchers.IO) {
        if (synchronized(pending) { id in pending }) return@withContext emptyList()
        runCatching {
            val src = file(id)
            if (src.length() !in 1L..256 * 1024L) return@runCatching emptyList()
            Json.decodeFromString<List<DebugTraceEvent>>(src.readText()).takeLast(256)
        }.getOrDefault(emptyList())
    }

    fun delete(id: Uuid) = schedule(id) { null }

    fun schedule(id: Uuid, events: () -> List<DebugTraceEvent>?) {
        synchronized(pending) {
            pending[id] = events
            if (writing) return
            writing = true
        }
        scope.launch(Dispatchers.IO) {
            while (true) {
                val (key, snapshot) = synchronized(pending) {
                    val entry = pending.entries.firstOrNull() ?: run {
                        writing = false
                        return@launch
                    }
                    entry.toPair()
                }
                runCatching {
                    val dest = file(key)
                    val batch = snapshot()
                    if (batch == null) {
                        dest.delete()
                    } else {
                        dir.mkdirs()
                        val tmp = File(dir, "$key.tmp")
                        tmp.writeText(Json.encodeToString(batch))
                        if (!tmp.renameTo(dest)) tmp.delete()
                        dir.listFiles { f -> f.extension == "events" }?.sortedByDescending { it.lastModified() }
                            ?.drop(32)?.forEach { it.delete() }
                    }
                }
                synchronized(pending) { if (pending[key] === snapshot) pending.remove(key) }
            }
        }
    }
}
