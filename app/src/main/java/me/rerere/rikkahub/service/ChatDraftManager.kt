package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.mapLocalFileUrls

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.net.URI
import java.net.URLDecoder
import kotlin.io.resolveSibling
import kotlin.uuid.Uuid

internal const val CHAT_DRAFTS_FILE = "chat_drafts.json"
private const val TAG = "ChatDraftManager"
private const val DEFAULT_MAX_DRAFTS = 100
private const val DEFAULT_SAVE_DEBOUNCE_MS = 300L

internal data class LegacyDraft(val preset: Uuid, val updatedAt: Long) {
    val id: Uuid = Uuid.parse(java.util.UUID.nameUUIDFromBytes("rikkahub/draft/$preset/$updatedAt".toByteArray()).toString())
}

sealed interface DraftKey {
    val storageKey: String

    /** 从第一次输入到发送后始终按会话 ID 绑定 */
    data class Conversation(val conversationId: Uuid) : DraftKey {
        override val storageKey: String = "$CONV_PREFIX$conversationId"
    }

    /** 仅用于读取旧版槽位。新草稿不再按预设寻址。 */
    data class NewChat(val assistantId: Uuid) : DraftKey {
        override val storageKey: String = "$NEW_PREFIX$assistantId"
    }

    companion object {
        private const val CONV_PREFIX = "conv:"
        private const val NEW_PREFIX = "new:"

        fun parse(raw: String): DraftKey? = when {
            raw.startsWith(CONV_PREFIX) -> runCatching {
                Conversation(Uuid.parse(raw.removePrefix(CONV_PREFIX)))
            }.getOrNull()

            raw.startsWith(NEW_PREFIX) -> runCatching {
                NewChat(Uuid.parse(raw.removePrefix(NEW_PREFIX)))
            }.getOrNull()

            else -> null
        }
    }
}

@Serializable
data class ChatDraft(
    val text: String = "",
    val attachments: List<UIMessagePart> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
    // 编辑历史消息的上下文仅在当次运行内存里保留，重启后不恢复半截编辑态以免节点已变或误删原消息附件
    @Transient val editingMessage: Uuid? = null,
    @Transient val editingVersion: String? = null,
    @Transient val editingReasoning: String? = null,
    @Transient val editingParts: List<UIMessagePart>? = null,
) {
    val isEmpty: Boolean
        get() = text.isBlank() && attachments.isEmpty() && editingMessage == null

    /** 是否需要写入磁盘（仅持久化普通未发送草稿，排除空草稿和半截历史编辑态） */
    val isPersistable: Boolean
        get() = editingMessage == null && (text.isNotBlank() || attachments.isNotEmpty())

    fun hasSameContent(other: ChatDraft): Boolean =
        text == other.text &&
            attachments == other.attachments &&
            editingMessage == other.editingMessage && editingVersion == other.editingVersion &&
            editingReasoning == other.editingReasoning &&
            editingParts == other.editingParts

    fun localAttachmentUrls(): Set<String> =
        (attachments + editingParts.orEmpty()).draftLocalFileUrls()
}

@Serializable
private data class PersistedDraftsPayload(
    val version: Int = 2,
    val drafts: Map<String, ChatDraft> = emptyMap(),
)

/**
 * 全局聊天输入草稿管理器：
 * - 内存层实时读写，支持跨 `clearAndNavigate` 页面切换保留文本、未发附件及内存态消息编辑上下文；
 * - 磁盘层 300ms 防抖原子写入 `chat_drafts.json`，跨进程重启保留未发文本与本地附件；
 * - 追踪每个槽位的当前活跃持有者（`ownerId`），防止页面转场动画期间旧 `ChatVM.onCleared()` 晚到覆盖新状态；
 * - 在草稿被丢弃、覆盖或 LRU 淘汰时回调清理未引用的本地附件文件，避免产生磁盘孤儿文件。
 */
class ChatDraftManager(
    private val storageFile: File,
    private val scope: CoroutineScope,
    private val json: Json = JsonInstant,
    private val maxDrafts: Int = DEFAULT_MAX_DRAFTS,
    private val saveDebounceMs: Long = DEFAULT_SAVE_DEBOUNCE_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val fileExists: (String) -> Boolean = ::defaultLocalFileExists,
    private val logWarning: (String, Throwable) -> Unit = { message, error ->
        runCatching { Log.w(TAG, message, error) }
    },
) {
    private class ActiveOwner(
        val ownerId: Uuid,
        val snapshotProvider: () -> ChatDraft,
        val onDiscarded: () -> Unit,
    )

    private val lock = Any()
    private val saveJobLock = Any()
    private val diskWriteLock = Any()
    private var loaded = false
    private var unknownReferences = false
    private var saveJob: Job? = null
    private val drafts = LinkedHashMap<DraftKey, ChatDraft>()
    private val activeOwners = HashMap<DraftKey, ActiveOwner>()

    @Volatile
    private var orphanAttachmentHandler: ((Set<String>) -> Unit)? = null

    init {
        require(maxDrafts >= 1) { "maxDrafts must be >= 1" }
    }

    private var canAttachConversation: (Uuid) -> Boolean = { true }

    /** The page holds a session reference until detach. Its deletion bit is published before
     * [discard] takes this same lock. Either discard sees the owner, or install sees deletion. */
    internal fun setConversationOwnerCheck(check: (Uuid) -> Boolean) = synchronized(lock) {
        canAttachConversation = check
    }

    private fun canAttachLocked(key: DraftKey) = key !is DraftKey.Conversation || canAttachConversation(key.conversationId)

    fun setOrphanAttachmentHandler(handler: (Set<String>) -> Unit) {
        orphanAttachmentHandler = handler
    }

    fun ensureLoaded() {
        synchronized(lock) {
            ensureLoadedLocked()
        }
    }

    /**
     * 绑定当前页面持有者并读取该槽位的草稿。
     * 若同一槽位的旧 `ChatVM` 仍处于退出动画尚未 `onCleared()`，先同步拉取其最新快照再移交所有权。
     */
    fun attachAndRestore(
        key: DraftKey,
        ownerId: Uuid,
        snapshotProvider: () -> ChatDraft = { ChatDraft() },
        onDiscarded: () -> Unit = {},
    ): ChatDraft? {
        var persistNeeded = false
        val orphaned = mutableSetOf<String>()
        val result = synchronized(lock) {
            ensureLoadedLocked()
            if (!canAttachLocked(key)) return null
            val previousOwner = activeOwners[key]
            if (previousOwner != null && previousOwner.ownerId != ownerId) {
                val latestFromPrevious = runCatching { previousOwner.snapshotProvider() }.getOrNull()
                if (latestFromPrevious != null) {
                    if (putOrRemoveLocked(key, latestFromPrevious, orphaned)) {
                        persistNeeded = true
                    }
                }
            }
            activeOwners[key] = ActiveOwner(
                ownerId = ownerId,
                snapshotProvider = snapshotProvider,
                onDiscarded = onDiscarded,
            )
            sanitizeAndGetLocked(key).also { (_, changed) ->
                if (changed) persistNeeded = true
            }.first.also {
                orphaned.removeAll(allReferencedUrlsLocked())
            }
        }
        if (persistNeeded) requestSave()
        notifyOrphanAttachments(orphaned)
        return result
    }

    /**
     * 外部传入初始输入（如系统分享文本/图片）时直接绑定所有权并写入初始草稿，不恢复旧草稿。
     */
    fun bindOwner(
        key: DraftKey,
        ownerId: Uuid,
        initialDraft: ChatDraft,
        snapshotProvider: () -> ChatDraft = { ChatDraft() },
        onDiscarded: () -> Unit = {},
    ): Boolean {
        var persistNeeded = false
        val orphaned = mutableSetOf<String>()
        synchronized(lock) {
            ensureLoadedLocked()
            if (!canAttachLocked(key)) return false
            activeOwners[key] = ActiveOwner(
                ownerId = ownerId,
                snapshotProvider = snapshotProvider,
                onDiscarded = onDiscarded,
            )
            if (putOrRemoveLocked(key, initialDraft, orphaned)) {
                persistNeeded = true
            }
            orphaned.removeAll(allReferencedUrlsLocked())
        }
        if (persistNeeded) requestSave()
        notifyOrphanAttachments(orphaned)
        return true
    }

    /**
     * 实时同步输入状态快照到内存，并在需要落盘时触发防抖写盘。
     */
    fun update(key: DraftKey, ownerId: Uuid, draft: ChatDraft) {
        var persistNeeded = false
        val orphaned = mutableSetOf<String>()
        synchronized(lock) {
            ensureLoadedLocked()
            val currentOwner = activeOwners[key]
            if (currentOwner?.ownerId != ownerId) {
                return
            }
            if (putOrRemoveLocked(key, draft, orphaned)) {
                persistNeeded = true
            }
            orphaned.removeAll(allReferencedUrlsLocked())
        }
        if (persistNeeded) requestSave()
        notifyOrphanAttachments(orphaned)
    }

    internal fun legacyDrafts(): List<LegacyDraft> = synchronized(lock) {
        ensureLoadedLocked()
        drafts.keys.filterIsInstance<DraftKey.NewChat>().map { LegacyDraft(it.assistantId, drafts.getValue(it).updatedAt) }
    }

    /** Create the directory entry before moving text. A failed insert leaves the old owner intact.
     * Derive a stable destination so a restart between the two writes can reuse the empty header. */
    internal suspend fun migrateLegacy(retain: suspend (id: Uuid, presetId: Uuid) -> Boolean) {
        val pending = legacyDrafts()
        for (draft in pending) {
            if (retain(draft.id, draft.preset)) claimLegacy(draft.preset, DraftKey.Conversation(draft.id))
        }
        if (pending.isNotEmpty()) flushToDisk()
    }

    /** Claim a legacy slot at most once, before attaching a new owner. Never replace an existing draft. */
    internal fun claimLegacy(assistantId: Uuid, to: DraftKey.Conversation): Boolean {
        synchronized(lock) {
            ensureLoadedLocked()
            val key = DraftKey.NewChat(assistantId)
            if (to in drafts || to in activeOwners || key in activeOwners) return false
            drafts[to] = drafts.remove(key) ?: return false
        }
        requestSave()
        return true
    }

    /**
     * 已开始的会话点击发送或完成消息编辑时清除草稿（附件已移交消息，不触发孤儿文件删除）。
     */
    fun clearOnSend(key: DraftKey, ownerId: Uuid) {
        var persistNeeded = false
        synchronized(lock) {
            ensureLoadedLocked()
            val currentOwner = activeOwners[key]
            if (currentOwner?.ownerId != ownerId) {
                return
            }
            val removed = drafts.remove(key)
            if (removed?.isPersistable == true) {
                persistNeeded = true
            }
        }
        if (persistNeeded) requestSave()
    }

    /**
     * `ChatVM.onCleared()` 兜底同步：仅当当前 `ownerId` 仍是该槽位持有者时写入最终快照并释放持有权。
     */
    fun detach(key: DraftKey, ownerId: Uuid, finalDraft: ChatDraft) {
        var persistNeeded = false
        val orphaned = mutableSetOf<String>()
        synchronized(lock) {
            ensureLoadedLocked()
            val currentOwner = activeOwners[key]
            if (currentOwner == null || currentOwner.ownerId != ownerId) {
                return
            }
            activeOwners.remove(key)
            if (putOrRemoveLocked(key, finalDraft, orphaned)) {
                persistNeeded = true
            }
            orphaned.removeAll(allReferencedUrlsLocked())
        }
        if (persistNeeded) requestSave()
        notifyOrphanAttachments(orphaned)
    }

    /**
     * 删除会话时彻底丢弃草稿，返回该草稿曾引用的本地文件 URL（已排除其他草稿仍在引用的文件）。
     */
    fun discard(key: DraftKey): Set<String> {
        var persistNeeded = false
        var discardedOwner: ActiveOwner? = null
        val orphaned = mutableSetOf<String>()
        synchronized(lock) {
            ensureLoadedLocked()
            discardedOwner = activeOwners.remove(key)
            val liveUrls = runCatching {
                discardedOwner?.snapshotProvider?.invoke()?.localAttachmentUrls()
            }.getOrNull().orEmpty()
            orphaned.addAll(liveUrls)

            val removed = drafts.remove(key)
            if (removed != null) {
                orphaned.addAll(removed.localAttachmentUrls())
                if (removed.isPersistable) {
                    persistNeeded = true
                }
            }
            orphaned.removeAll(allReferencedUrlsLocked())
        }
        if (persistNeeded) requestSave()
        discardedOwner?.onDiscarded?.invoke()
        return orphaned
    }

    fun getDraft(key: DraftKey): ChatDraft? {
        var persistNeeded = false
        val draft = synchronized(lock) {
            ensureLoadedLocked()
            sanitizeAndGetLocked(key).also { (_, changed) ->
                if (changed) persistNeeded = true
            }.first
        }
        if (persistNeeded) requestSave()
        return draft
    }

    /** 当前所有草稿（含活跃输入框）引用的本地 `file://` 附件集合，用于防止垃圾清理误删 */
    fun allReferencedLocalFileUrls(): Set<String> = synchronized(lock) {
        ensureLoadedLocked()
        check(!unknownReferences) { "Cannot determine references in damaged drafts" }
        allReferencedUrlsLocked(strict = true)
    }

    private fun snapshot() = synchronized(lock) {
        ensureLoadedLocked()
        PersistedDraftsPayload(drafts = drafts.entries.filter { it.value.isPersistable }
            .associate { it.key.storageKey to it.value })
    }

    internal fun backupSnapshot(): String = json.encodeToString(snapshot())

    internal fun flushToDisk() {
        synchronized(diskWriteLock) {
            val snapshot = snapshot()
            try {
                val tmpFile = storageFile.resolveSibling("${storageFile.name}.tmp")
                if (snapshot.drafts.isEmpty()) {
                    if (storageFile.exists()) storageFile.delete()
                    if (tmpFile.exists()) tmpFile.delete()
                    return
                }
                storageFile.parentFile?.mkdirs()
                tmpFile.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
                if (!tmpFile.renameTo(storageFile)) {
                    tmpFile.copyTo(storageFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                logWarning("Failed to persist chat drafts to ${storageFile.absolutePath}", e)
            }
        }
    }

    private fun requestSave() {
        synchronized(saveJobLock) {
            saveJob?.cancel()
            saveJob = scope.launch {
                if (saveDebounceMs > 0) {
                    delay(saveDebounceMs)
                }
                withContext(ioDispatcher) {
                    flushToDisk()
                }
            }
        }
    }

    private fun notifyOrphanAttachments(urls: Set<String>) {
        if (urls.isNotEmpty()) {
            orphanAttachmentHandler?.invoke(urls)
        }
    }

    private fun preserveOriginal() {
        val original = storageFile.resolveSibling("${storageFile.name}.original")
        if (original.exists()) return
        val temp = original.resolveSibling("${original.name}.tmp")
        storageFile.copyTo(temp, overwrite = true)
        check(temp.renameTo(original)) { "Could not retain original draft file" }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!storageFile.isFile) return
        try {
            val rawText = storageFile.readText(Charsets.UTF_8)
            if (rawText.isBlank()) return
            val payload = json.decodeFromString<PersistedDraftsPayload>(rawText)
            require(payload.version in 1..2)
            if (payload.drafts.keys.any { DraftKey.parse(it) is DraftKey.NewChat }) preserveOriginal()
            payload.drafts.entries
                .mapNotNull { (rawKey, draft) ->
                    val parsedKey = DraftKey.parse(rawKey) ?: return@mapNotNull null
                    if (draft.isEmpty) return@mapNotNull null
                    parsedKey to draft
                }
                .sortedBy { (_, draft) -> draft.updatedAt }
                .takeLast(maxDrafts)
                .forEach { (key, draft) ->
                    drafts[key] = draft
                }
        } catch (e: Exception) {
            unknownReferences = true
            preserveOriginal()
            logWarning("Failed to read chat drafts from ${storageFile.absolutePath}, resetting", e)
            drafts.clear()
        }
    }

    /**
     * 更新或移除内存草稿，执行 LRU 容量淘汰。
     * @return 磁盘持久化内容是否发生变化
     */
    private fun putOrRemoveLocked(
        key: DraftKey,
        incoming: ChatDraft,
        displacedUrls: MutableSet<String>?,
    ): Boolean {
        val previous = drafts[key]
        if (incoming.isEmpty) {
            val removed = drafts.remove(key) ?: return false
            displacedUrls?.addAll(removed.localAttachmentUrls())
            return removed.isPersistable
        }

        if (previous != null && previous.hasSameContent(incoming)) {
            return false
        }

        val stored = incoming.copy(updatedAt = nowMillis())
        drafts[key] = stored
        if (previous != null) {
            displacedUrls?.addAll(previous.localAttachmentUrls() - stored.localAttachmentUrls())
        }

        var persistChanged = previous?.isPersistable == true || stored.isPersistable
        while (drafts.size > maxDrafts) {
            val candidate = drafts.entries
                .filter { it.key != key && it.key !in activeOwners }
                .minByOrNull { it.value.updatedAt }
                ?: drafts.entries
                    .filter { it.key != key }
                    .minByOrNull { it.value.updatedAt }
                ?: break
            val evicted = drafts.remove(candidate.key)
            if (evicted != null) {
                displacedUrls?.addAll(evicted.localAttachmentUrls())
                if (evicted.isPersistable) persistChanged = true
            }
        }
        return persistChanged
    }

    private fun sanitizeAndGetLocked(key: DraftKey): Pair<ChatDraft?, Boolean> {
        val existing = drafts[key] ?: return null to false
        val validAttachments = existing.attachments.filter(::isAttachmentAvailable)
        if (validAttachments.size == existing.attachments.size) {
            return existing to false
        }
        val cleaned = existing.copy(attachments = validAttachments)
        return if (cleaned.isEmpty) {
            drafts.remove(key)
            null to existing.isPersistable
        } else {
            drafts[key] = cleaned
            cleaned to existing.isPersistable
        }
    }

    private fun isAttachmentAvailable(part: UIMessagePart): Boolean {
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Document -> part.url
            else -> null
        } ?: return true
        return if (url.startsWith("file:")) fileExists(url) else true
    }

    private fun allReferencedUrlsLocked(strict: Boolean = false): Set<String> = buildSet {
        drafts.values.forEach { addAll(it.localAttachmentUrls()) }
        activeOwners.values.forEach { owner ->
            val snapshot = runCatching { owner.snapshotProvider().localAttachmentUrls() }
            if (strict) addAll(snapshot.getOrThrow()) else snapshot.getOrNull()?.let(::addAll)
        }
    }
}

private fun List<UIMessagePart>.draftLocalFileUrls(): Set<String> = buildSet {
    this@draftLocalFileUrls.forEach { part ->
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Tool -> {
                addAll(part.output.draftLocalFileUrls())
                null
            }

            else -> null
        }
        if (url?.startsWith("file:") == true) add(url)
    }
}

internal fun resolveLocalFileFromUrl(url: String): File? {
    if (!url.startsWith("file:")) return null
    return runCatching { File(URI(url)) }.getOrElse {
        val rawPath = url.removePrefix("file://").removePrefix("file:")
        if (rawPath.isBlank()) null
        else runCatching {
            File(URLDecoder.decode(rawPath, Charsets.UTF_8.name()))
        }.getOrElse { File(rawPath) }
    }
}

private fun defaultLocalFileExists(url: String): Boolean {
    val file = resolveLocalFileFromUrl(url) ?: return true
    return file.exists()
}

/** Rebind only managed URLs, not matching text or paths embedded in a user message. */
internal fun relocateDraftAttachments(staged: File, relocate: (String) -> String) {
    if (!staged.isFile) return
    val payload = JsonInstant.decodeFromString<PersistedDraftsPayload>(staged.readText())
    val drafts = payload.drafts.mapValues { (_, draft) ->
        draft.copy(attachments = draft.attachments.map { it.mapLocalFileUrls(relocate) })
    }
    if (drafts != payload.drafts) staged.writeText(JsonInstant.encodeToString(payload.copy(drafts = drafts)))
}

/** Only the staged copy is touched. A DB backup must not silently erase newer unsent input. */
internal fun stageChatDrafts(staged: File, live: File) {
    if (!staged.isFile) return // Archives predating draft backup keep local slots intact.
    fun read(file: File): Map<String, ChatDraft> {
        val payload = JsonInstant.decodeFromString<PersistedDraftsPayload>(file.readText())
        require(payload.version in 1..2 && payload.drafts.keys.all { DraftKey.parse(it) != null }) { "无效的草稿备份" }
        return payload.drafts
    }
    val incoming = read(staged)
    if (!live.isFile) return
    val current = read(live)
    val merged = incoming.toMutableMap()
    for ((key, draft) in current) {
        if ((merged[key]?.updatedAt ?: Long.MIN_VALUE) <= draft.updatedAt) merged[key] = draft
    }
    if (merged != incoming) staged.writeText(JsonInstant.encodeToString(PersistedDraftsPayload(drafts = merged)))
}
