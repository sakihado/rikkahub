package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.ai.context.blockVersion
import me.rerere.rikkahub.data.ai.context.withOmissions
import me.rerere.rikkahub.data.ai.context.forkStage
import me.rerere.rikkahub.data.ai.context.forkWork
import me.rerere.rikkahub.data.ai.context.version
import kotlin.uuid.Uuid

private val forkTitleSuffixRegex = Regex("""\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    // 源标题已带 (N) 后缀时递增序号，避免多次 fork 后叠加成 xxx(1)(1)(1)
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.plus(1) ?: 1
    return generateSequence(start) { it + 1 }
        .map { "$baseTitle($it)" }
        .first { it !in existingTitles }
}

/**
 * 从开头复制到 [messageId] 所在的节点（含），得到一个新会话；没有这条消息时返回 null。
 *
 * 继承助手、系统提示词、提示词注入、会话配置、工作目录和文件夹，标题在 [existingTitles] 中顺延编号。
 * 节点换新 id；本地附件经 [copyFile] 复制一份，两个会话之后各删各的文件，互不影响。
 */
internal fun Conversation.fork(
    messageId: Uuid,
    existingTitles: Set<String>,
    access: DataAccess? = null,
    expectedPrefix: String? = null,
    copyFile: (url: String) -> String,
): Conversation? {
    val nodeIndex = messageNodes.indexOfFirst { node -> node.candidates?.any { it.id == messageId } ?: node.messages.any { it.id == messageId } }
    if (nodeIndex == -1) return null
    val target = messageNodes[nodeIndex]
    if (target.candidates != null && target.selectedId != messageId) return null
    if (expectedPrefix != null && prefixKey(messageId) != expectedPrefix) {
        return null
    }
    val source = messageNodes.take(nodeIndex + 1)
    val nodes = source.map { node ->
        val candidates = node.candidates
        // Favorites refer to the source node ID; a fork does not create favorite rows.
        if (candidates != null) node.copy(id = Uuid.random(), isFavorite = false, candidates = candidates.map { candidate ->
            // Copy evidence, never the original session's inbox or authority to run a call.
            val returned = candidate.returnedInputs.mapTo(mutableSetOf()) { it.id }
            candidate.copy(pending = emptyList(), originals = candidate.originals.mapNotNull { item ->
                when {
                    item.id in returned -> null
                    item is ModelStep && item.supplements.any(returned::contains) -> item.copy(supplements = emptyList())
                    else -> item.forkFiles(copyFile)
                }
            })
        }) else node.copy(id = Uuid.random(), isFavorite = false, messages = node.messages.map { message ->
            message.copy(parts = message.parts.map { it.mapLocalFileUrls(copyFile) })
        })
    }
    // Rebind evidence inside every copied alternative, never against a flattened display card.
    fun List<MessageNode>.materials() = flatMap { node ->
        node.candidates?.flatMap { it.originalRows() } ?: node.messages
    }
    val originals = source.materials().associateBy { it.id }
    val copies = nodes.materials().associateBy { it.id }
    val copiedIds = copies.keys + nodes.flatMap { it.candidates.orEmpty() }.map { it.id }
    fun ContextSource.rebind(): ContextSource? {
        val old = originals[this.messageId] ?: return null
        val new = copies[this.messageId] ?: return null
        if (old.originalSite == null || index < 0) return this
        if (index !in old.parts.indices || version != old.blockVersion(index)) return null
        return copy(version = new.blockVersion(index))
    }
    val omitted = contextState.omitted.mapNotNullTo(mutableSetOf()) {
        it.copy(source = it.source.rebind() ?: return@mapNotNullTo null)
    }
    val oldStages = originals.values.toList().withOmissions(contextState.omitted).associateBy { it.id }
    val newStages = copies.values.toList().withOmissions(omitted).associateBy { it.id }
    val retainedIds = mutableSetOf<Uuid>()
    val retained = contextState.checkpoints.mapNotNull { entry ->
        if (entry.evidence != null) return@mapNotNull entry.forkStage(oldStages, newStages)
        if (entry.parentId != null && entry.parentId !in retainedIds) return@mapNotNull null
        if (entry.replaced.orEmpty().any { it.messageId !in copiedIds }) return@mapNotNull null
        val covered = entry.covered.map { range ->
            val message = originals[range.id] ?: return@mapNotNull null
            if (range.partCount != message.parts.size || range.version != null && range.version != message.version()) {
                return@mapNotNull null
            }
            range.copy(version = copies.getValue(range.id).version())
        }
        val batch = entry.batch?.let { batch ->
            val reply = originals[batch.replyId] ?: return@mapNotNull null
            val user = originals[batch.userId] ?: return@mapNotNull null
            if (batch.throughParts !in 1 until reply.parts.size ||
                batch.version != null && batch.version != reply.version(batch.throughParts) ||
                batch.userVersion != null && batch.userVersion != user.version()) return@mapNotNull null
            batch.copy(version = copies.getValue(reply.id).version(batch.throughParts),
                userVersion = copies.getValue(user.id).version())
        }
        retainedIds += entry.id
        entry.copy(covered = covered, batch = batch)
    }
    return Conversation(
        id = Uuid.random(),
        assistantId = assistantId,
        title = forkConversationTitle(title, existingTitles),
        messageNodes = nodes,
        customSystemPrompt = customSystemPrompt,
        modeInjectionIds = modeInjectionIds,
        lorebookIds = lorebookIds,
        config = config?.withoutPrivileges()?.copy(pendingFirstSend = false),
        dataScopeId = dataScopeId,
        contextState = contextState.copy(
            checkpoints = retained,
            regeneratingReplyId = null,
            omitted = omitted,
            ignoreSignatures = contextState.ignoreSignatures.intersect(copiedIds),
            pins = contextState.pins.mapNotNullTo(mutableSetOf()) { it.rebind() },
            summaries = contextState.summaries.filter { it.source.messageId in copiedIds },
            excludedMessages = contextState.excludedMessages.filterTo(mutableSetOf(), copiedIds::contains),
            decisionReferences = emptySet(), // Re-establish exact coverage on the new branch.
            retain = emptySet(), // A one-answer request never transfers to a new conversation.
            agreements = contextState.agreements.filter { it.branch.all(copiedIds::contains) },
            work = contextState.forkWork(originals, copies, access),
            records = emptyList(),
            lastUnproductiveSource = null,
            trimmed = contextState.trimmed.mapNotNullTo(mutableSetOf()) { item ->
                if (item.messageId !in copiedIds) return@mapNotNullTo null
                val version = item.version ?: return@mapNotNullTo item
                val bound = ContextSource(item.messageId, item.partIndex, version).rebind() ?: return@mapNotNullTo null
                item.copy(version = bound.version)
            },
        ),
        workspaceCwd = workspaceCwd,
        folderId = folderId,
    )
}

private fun HistoryOriginal.forkFiles(copy: (String) -> String): HistoryOriginal = when (this) {
    is AuthoredText -> copy(parts = parts.map { it.mapLocalFileUrls(copy) })
    is ImportedMaterial -> copy(parts = parts.map { it.mapLocalFileUrls(copy) })
    is RemoteObservation -> copy(changes = changes.mapValues { it.value.mapLocalFileUrls(copy) })
    is HistoryInput -> copy(parts = parts.map { it.mapLocalFileUrls(copy) })
    is LocalResult -> copy(output = output.map { it.mapLocalFileUrls(copy) })
    is ModelResponse -> copy(blocks = blocks.map { block ->
        when (block) {
            is ResponseBlock.Content -> block.copy(part = block.part.mapLocalFileUrls(copy))
            is ResponseBlock.External -> block.copy(part = block.part.copy(output = block.part.output.map { it.mapLocalFileUrls(copy) }))
            is ResponseBlock.Call -> block
        }
    })
    else -> this
}
