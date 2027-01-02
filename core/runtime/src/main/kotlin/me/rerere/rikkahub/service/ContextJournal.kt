package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.context.ContextResearch
import me.rerere.rikkahub.data.ai.context.ResearchLink
import me.rerere.rikkahub.data.ai.context.ResearchRow
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Process-local opt-in, durable private files. No dependency on the diagnostic grant registry.
 * A producer only snapshots scalar facts and trySends. Even a reader holding the disk lock cannot
 * suspend a producer. Clear/delete retire tickets under the same lock as append, not via the lossy queue. */
class ContextJournal internal constructor(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val capacity: Long = 128L * 1024 * 1024,
    private val segmentSize: Int = 512 * 1024,
    private val directory: () -> File,
) {
    private class Ticket {
        @Volatile var retired = false
        val dropped = AtomicLong()
    }
    private data class Pending(val ticket: Ticket, val row: ResearchRow)
    private val tickets = mutableMapOf<Uuid, Ticket>()
    private val active = MutableStateFlow(false)
    val enabled = active.asStateFlow()
    @Volatile private var epoch = Any()
    private val disk = Mutex()
    private val queue = Channel<Pending>(512)
    private val writer by lazy {
        scope.launch(dispatcher) {
            for ((ticket, row) in queue) {
                try {
                    val bytes = (Json.encodeToString(row) + "\n").toByteArray()
                    disk.withLock {
                        if (ticket.retired) return@withLock
                        try {
                            append(row.link.conversationId, bytes)
                        } catch (e: Exception) {
                            // A partial append must not make the next valid line unreadable.
                            segments = null
                            throw e
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ticket.dropped.incrementAndGet()
                }
            }
        }
    }

    @Synchronized fun setEnabled(value: Boolean) {
        if (value == active.value) return
        if (value) writer
        epoch = Any()
        active.value = value
    }

    @Synchronized private fun ticket(id: Uuid) = tickets.getOrPut(id, ::Ticket)

    @Synchronized internal fun open(link: ResearchLink): ContextResearch? {
        val generation = epoch
        if (!active.value) return null
        val ticket = ticket(link.conversationId)
        return ContextResearch(
            current = { generation === epoch && !ticket.retired },
            offer = { event ->
                if (queue.trySend(Pending(ticket, ResearchRow(System.currentTimeMillis(), link, event))).isFailure) {
                    ticket.dropped.incrementAndGet()
                }
            },
            dropped = { ticket.dropped.incrementAndGet() },
        )
    }

    private class Segment(val file: File, val id: Uuid, val number: Long, var size: Long, val writable: Boolean)
    private var segments: MutableList<Segment>? = null
    private var total = 0L

    private fun inventory(): MutableList<Segment> {
        segments?.let { return it }
        val root = directory()
        check(root.isDirectory || root.mkdirs())
        val loaded = checkNotNull(root.listFiles()).mapNotNull { file ->
            if (file.extension != "jsonl") return@mapNotNull null
            val name = file.nameWithoutExtension
            val id = Uuid.parseOrNull(name.substringBefore('.')) ?: return@mapNotNull null
            val number = name.substringAfter('.').toLongOrNull() ?: return@mapNotNull null
            Segment(file, id, number, file.length(), false)
        }.sortedBy { it.number }.toMutableList()
        total = loaded.sumOf { it.size }
        segments = loaded
        return loaded
    }

    private fun append(id: Uuid, bytes: ByteArray) {
        check(bytes.size <= segmentSize && bytes.size <= capacity)
        val files = inventory()
        val number = maxOf(System.currentTimeMillis(), (files.lastOrNull()?.number ?: 0) + 1)
        while (total + bytes.size > capacity) {
            val old = files.first()
            check(old.file.delete() || !old.file.exists())
            files.removeAt(0)
            total -= old.size
            ticket(old.id).dropped.incrementAndGet()
        }
        val part = files.lastOrNull { it.id == id }?.takeIf { it.writable && it.size + bytes.size <= segmentSize }
            ?: Segment(File(directory(), "$id.$number.jsonl"), id, number, 0, true).also(files::add)
        part.file.appendBytes(bytes)
        part.size += bytes.size
        total += bytes.size
    }

    /** A stale preparation or an already queued item can never repopulate a cleared file. */
    suspend fun clear(id: Uuid? = null): Boolean = withContext(NonCancellable + dispatcher) {
        disk.withLock {
            synchronized(this@ContextJournal) {
                tickets.entries.removeAll { (target, ticket) ->
                    (id == null || id == target).also { if (it) ticket.retired = true }
                }
            }
            try {
                val files = inventory()
                var success = true
                files.removeAll { file ->
                    if (id != null && file.id != id) return@removeAll false
                    if (file.file.delete() || !file.file.exists()) {
                        total -= file.size
                        true
                    } else {
                        success = false
                        false
                    }
                }
                success
            } catch (_: Exception) {
                segments = null
                false
            }
        }
    }

    internal class Page(
        val rows: List<ResearchRow>, val next: String?, val retainedSince: Long?,
        val lossesThisProcess: Long, val incomplete: Boolean,
    )

    /** Cursor addresses a segment and a line from its beginning, so new appends do not shift pages.
     * Limit the scan even for a missing step. A rolled-away cursor continues with older retained files. */
    internal suspend fun read(id: Uuid, step: Uuid?, cursor: String?, limit: Int, visible: (ResearchRow) -> Boolean): Page =
        withContext(dispatcher) {
            val before = cursor?.substringBefore(':')?.toLong() ?: Long.MAX_VALUE
            val end = cursor?.substringAfter(':')?.toInt() ?: Int.MAX_VALUE
            require(end >= 0 && limit in 1..20)
            disk.withLock {
                val rows = mutableListOf<ResearchRow>()
                val files = try {
                    inventory().filter { it.id == id }
                } catch (_: Exception) {
                    return@withLock Page(emptyList(), null, null, ticket(id).dropped.get(), true)
                }
                val since = files.firstOrNull()?.number
                var incomplete = cursor != null && files.none { it.number == before }
                fun page(next: String?) = Page(rows, next, since, ticket(id).dropped.get(), incomplete)
                var scanned = 0
                for (file in files.asReversed()) {
                    if (file.number > before) continue
                    if (++scanned > 4) return@withLock page("${file.number}:${Int.MAX_VALUE}")
                    if (file.size > segmentSize) {
                        incomplete = true
                        continue
                    }
                    val lines = try {
                        file.file.readLines()
                    } catch (_: java.io.IOException) {
                        incomplete = true
                        continue
                    }
                    val through = if (file.number == before) minOf(end, lines.size) else lines.size
                    for (i in through - 1 downTo 0) {
                        val row = runCatching { Json.decodeFromString<ResearchRow>(lines[i]) }.getOrNull()
                        if (row == null || row.link.conversationId != id) {
                            incomplete = true
                            continue
                        }
                        if (step != null && row.link.stepId != step || !visible(row)) continue
                        if (rows.size == limit) return@withLock page("${file.number}:${i + 1}")
                        rows += row
                    }
                }
                page(null)
            }
        }
}
