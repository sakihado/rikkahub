package me.rerere.rikkahub.data.ai.history

import kotlin.uuid.Uuid

interface ArchiveReader {
    suspend fun <T> withArchive(
        conversationId: Uuid,
        archiveId: String,
        expectedBytes: Long? = null,
        prefix: String = "",
        block: suspend HistoryText.() -> T,
    ): T
}
