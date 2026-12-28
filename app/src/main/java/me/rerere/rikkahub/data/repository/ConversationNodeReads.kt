package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import kotlinx.coroutines.CancellationException
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.validateHistory
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import kotlin.uuid.Uuid

/** A bad row is not a failed query. FTS may drop stale hits for that row only after scanning every page. */
internal suspend fun readConversationNodes(
    forIndex: Boolean,
    favoriteNodeIds: Set<Uuid> = emptySet(),
    onSkipped: () -> Unit = {},
    originals: Map<Uuid, Map<Uuid, HistoryCandidate>>? = null,
    readPage: suspend (limit: Int, offset: Int) -> List<MessageNodeEntity>,
): List<MessageNode> {
    val nodes = mutableListOf<MessageNode>()
    var offset = 0
    val pageSize = 64
    while (true) {
        val page = try {
            readPage(pageSize, offset)
        } catch (e: SQLiteBlobTooBigException) {
            if (forIndex || originals != null) throw e
            e.printStackTrace()
            offset += pageSize
            continue
        } catch (e: CancellationException) {
            // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
            throw e
        } catch (e: IllegalStateException) {
            if (forIndex || originals != null) throw e
            e.printStackTrace()
            offset += pageSize
            continue
        }
        if (page.isEmpty()) break
        page.forEach { entity ->
            val nodeId = Uuid.parseOrNull(entity.id)
            if (originals != null) {
                check(entity.nodeIndex == nodes.size) { "Incomplete node order" }
                val candidates = originals.getValue(checkNotNull(nodeId))
                val order = JsonInstant.decodeFromString<List<Uuid>>(entity.messages)
                check(order.size == candidates.size) { "Incomplete candidate directory" }
                nodes.add(
                    MessageNode(
                        id = nodeId,
                        candidates = order.map(candidates::getValue),
                        selectIndex = entity.selectIndex,
                        isFavorite = nodeId in favoriteNodeIds,
                    )
                )
                return@forEach
            }
            val messages = decodeNodeMessages(entity)
            if (nodeId == null || messages == null || entity.selectIndex !in messages.indices) {
                onSkipped()
                return@forEach
            }
            nodes.add(
                MessageNode(
                    id = nodeId,
                    messages = messages,
                    selectIndex = entity.selectIndex,
                    isFavorite = favoriteNodeIds.contains(nodeId)
                )
            )
        }
        // Advance by the number read, not the number decoded.
        offset += page.size
    }
    if (originals != null) {
        check(nodes.size == originals.size)
        nodes.validateHistory()
    }
    return nodes
}

private fun decodeNodeMessages(entity: MessageNodeEntity): List<UIMessage>? {
    fun decode(raw: String): List<UIMessage>? = try {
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
