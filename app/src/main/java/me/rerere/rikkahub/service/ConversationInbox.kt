package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.owns
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.settlement
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.localFileUrls
import kotlin.uuid.Uuid

/** 收件箱里等待发给模型的一项 */
sealed interface InboxItem {
    val id: Uuid
}

/** Typed at the authorized command boundary. A receipt lookup is never a permission check. */
data class DiagnosticDispatch(val send: String?, val edit: String? = null) {
    init { require(send != null || edit != null) }
}

/** 用户输入：等当前这一轮结束后各自开一轮 */
data class QueuedMessage(
    override val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    // Optional in-memory observer; null result means the queued message was withdrawn.
    val reply: CompletableDeferred<String?>? = null,
    val diagnostic: DiagnosticDispatch? = null,
    // Direct handoff only: never exposed as an editable or restorable queue item.
    internal val assignment: InputOrigin.Assignment? = null,
    internal val savedPersonal: Boolean = false,
    internal val delivery: HistoryInput? = null,
    // Upper bound on eligibility, not authority. Neither durable() nor restore carries it.
    internal val submittedGrant: Uuid? = null,
    val searchOnly: Boolean = false,
) : InboxItem {
    val debugRequestId get() = diagnostic?.send
    val editedBy get() = diagnostic?.edit
    val isDelegated get() = diagnostic != null || assignment != null || delivery != null
    init {
        require(!searchOnly || savedPersonal && answer && !isDelegated)
        require(submittedGrant == null || !isDelegated)
        if (delivery != null) {
            require(delivery.origin is InputOrigin.Report || delivery.origin == InputOrigin.Runtime)
            require(id == delivery.id && parts == delivery.parts && assignment == null && answer &&
                !savedPersonal && diagnostic == null && reply == null)
        }
        if (assignment != null) require(id == assignment.call && answer && !savedPersonal && diagnostic == null && reply == null)
    }
    internal fun durable(): QueuedInput? {
        if (!savedPersonal) return null
        check(!isDelegated && reply == null)
        return QueuedInput(id, parts, answer, searchOnly)
    }
}

/** Capture provenance at submission, never infer authorship from a protocol role or display metadata. */
internal fun QueuedMessage.asHistoryInput() = delivery ?: HistoryInput(
    origin = assignment ?: diagnostic?.let { InputOrigin.Delegated(it.edit ?: it.send) } ?: InputOrigin.User,
    parts = parts,
    id = id,
    searchOnly = searchOnly,
)

/**
 * 运行时事件，例如后台命令结束：正在生成时在下一步请求模型前插进这一轮，空闲时单独开一轮。
 * [key] 标识事件来源，来源可以据此撤回已经不需要发送的通知。
 */
data class QueuedNotice(
    override val id: Uuid = Uuid.random(),
    val key: String,
    val notice: UIMessagePart.Notice,
) : InboxItem

data class InboxState(
    val items: List<InboxItem> = emptyList(),
    val paused: Boolean = false,
) {
    val messages: List<QueuedMessage> get() = items.filterIsInstance<QueuedMessage>()
    val notices: List<QueuedNotice> get() = items.filterIsInstance<QueuedNotice>()
}

/** 收件箱决定的下一轮 */
sealed interface InboxTurn {
    /** 发送这条用户输入；要回复时等待中的通知存成它之前的节点 */
    data class Message(val message: QueuedMessage) : InboxTurn

    /** 只有通知在等，单独开一轮；通知在开始时用 [ConversationInbox.takeNotices] 取 */
    data object Notices : InboxTurn
}

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retained = conversations.flatMapTo(LinkedHashSet()) { it.attachmentUrls() }
    retained.addAll(pendingMessages.flatMap { it.parts }.localFileUrls())
    return previous.parts.localFileUrls() - retained
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

/**
 * 会话收件箱：等待发给模型的用户输入和运行时事件，进入会话历史之前都放在这里。
 *
 * 暂停只挡住开始新的一轮；正在进行的一轮仍然会在步骤之间取走通知。
 */
class ConversationInbox {
    private val mutableState = MutableStateFlow(InboxState())

    /** Unlike a notice or queued turn this is never removed by takeNext/takeNotices. The durable
     * inbox is part of the session snapshot, not a second queue with a separate persistence race. */
    internal fun supplement(chat: Conversation, action: ConversationAction.Supplement): Conversation? {
        val (target, parts, previous, recall) = action
        if (parts?.isEmptyInputMessage() == true) return null
        // Recall requires ownership of the exact pending revision, not authority to SEND
        // on the active branch. A committed step has already removed it from this inbox.
        if (recall) {
            if (parts != null || previous == null) return null
        } else if (chat.supplementTarget() != target) return null
        // commitOriginal checked the exact owner under the session monitor.
        val pending = checkNotNull(chat.messageNodes[target.run.position].selectedCandidate).pending
        val next = when {
            previous == null -> pending + PendingSupplement(
                HistoryInput(InputOrigin.User, parts?.toList() ?: return null), target.run.id,
            )
            previous.executionId != target.run.id || previous.returned || previous !in pending -> return null
            recall -> pending.map { if (it == previous) it.copy(returned = true) else it }
            parts == null -> pending - previous
            else -> pending.map { entry ->
                if (entry != previous) entry else entry.copy(
                    input = entry.input.copy(parts = parts.toList()), revision = entry.revision + 1,
                )
            }
        }
        return chat.changeCandidate(target.nodeId) { it.copy(pending = next) }
    }

    val state = mutableState.asStateFlow()

    @Synchronized
    internal fun restore(inputs: List<QueuedInput>) {
        if (inputs.isEmpty()) return
        val restored = inputs.map { QueuedMessage(it.id, it.parts, it.answer, savedPersonal = true, searchOnly = it.searchOnly) }
        mutableState.value = InboxState(restored + state.value.items, paused = true)
    }

    /** A cross-session work order cannot overtake a message, consume a notice, or resume a pause. */
    internal fun acceptsDirect() = state.value.let { !it.paused && it.items.isEmpty() }

    private var stopNumber = 0L

    @Synchronized
    internal fun emptyPause(): Long? = stopNumber.takeIf { state.value.paused && state.value.messages.isEmpty() }

    @Synchronized
    internal fun accepted(input: QueuedInput, resume: Long?, submittedGrant: Uuid?): QueueReceipt {
        val current = state.value
        mutableState.value = current.copy(
            items = current.items + QueuedMessage(input.id, input.parts, input.answer,
                savedPersonal = true, submittedGrant = submittedGrant, searchOnly = input.searchOnly),
            paused = current.paused && (resume == null || resume != emptyPause()),
        )
        return if (state.value.paused) QueueReceipt.PAUSED else QueueReceipt.ACCEPTED
    }

    @Synchronized
    fun enqueue(
        parts: List<UIMessagePart>,
        answer: Boolean = true,
        reply: CompletableDeferred<String?>? = null,
        diagnostic: DiagnosticDispatch? = null,
        submittedGrant: Uuid? = null,
    ) {
        if (parts.isEmptyInputMessage()) {
            reply?.complete(null)
            return
        }
        mutableState.value = state.value.copy(
            items = state.value.items + QueuedMessage(
                parts = parts.toList(),
                answer = answer,
                reply = reply,
                diagnostic = diagnostic,
                submittedGrant = submittedGrant,
            ),
        )
    }

    /** 放入一条通知；同一来源已有没发出的通知时原地替换 */
    @Synchronized
    fun post(key: String, notice: UIMessagePart.Notice) {
        val items = state.value.items
        val index = items.indexOfFirst { it is QueuedNotice && it.key == key }
        mutableState.value = state.value.copy(
            items = if (index == -1) {
                items + QueuedNotice(key = key, notice = notice)
            } else {
                items.toMutableList().apply { set(index, (get(index) as QueuedNotice).copy(notice = notice)) }
            },
        )
    }

    /** 撤回还没发出的通知；已经发出的不受影响 */
    @Synchronized
    fun withdraw(key: String) {
        mutableState.value = state.value.copy(
            items = state.value.items.filterNot { it is QueuedNotice && it.key == key },
        )
    }

    /**
     * 取出下一轮：先发用户输入，只剩通知时单独开一轮。
     * 正在编辑的队首挡住后面的用户输入，但不挡通知。
     */
    @Synchronized
    fun takeNext(): InboxTurn? {
        val current = state.value
        if (current.paused) return null
        val head = current.messages.firstOrNull()
        if (head != null && !head.isEditing) {
            mutableState.value = current.copy(items = current.items.filterNot { it.id == head.id })
            return InboxTurn.Message(head)
        }
        return InboxTurn.Notices.takeIf { current.notices.isNotEmpty() }
    }

    /** A failed handshake must not eat the user's unsent text or automatically retry it. */
    @Synchronized
    internal fun holdUnsent(message: QueuedMessage) {
        val current = state.value
        mutableState.value = current.copy(items = listOf(message) + current.items.filterNot { it.id == message.id }, paused = true)
    }

    /** 取出全部通知，按放入顺序；不受暂停影响 */
    @Synchronized
    fun takeNotices(): List<UIMessagePart.Notice> {
        val current = state.value
        val notices = current.notices
        if (notices.isEmpty()) return emptyList()
        mutableState.value = current.copy(items = current.items.filterNot { it is QueuedNotice })
        return notices.map { it.notice }
    }

    @Synchronized
    fun remove(id: Uuid): InboxItem? {
        val removed = state.value.items.find { it.id == id } ?: return null
        mutableState.value = state.value.copy(items = state.value.items.filterNot { it.id == id })
        (removed as? QueuedMessage)?.reply?.complete(null)
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return null
        mutableState.value = state.value.copy(
            items = state.value.items.map { if (it.id == id) message.copy(isEditing = true) else it },
        )
        return message
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null, editor: String? = null): QueuedMessage? {
        if (parts != null && parts.isEmptyInputMessage()) return null
        val previous = state.value.messages.find { it.id == id } ?: return null
        mutableState.value = state.value.copy(
            items = state.value.items.map {
                if (it.id == id) {
                    previous.copy(parts = parts?.toList() ?: previous.parts, isEditing = false,
                        diagnostic = editor?.let { DiagnosticDispatch(previous.debugRequestId, it) } ?: previous.diagnostic,
                        submittedGrant = previous.submittedGrant.takeIf { editor == null },
                        searchOnly = previous.searchOnly && editor == null,
                        savedPersonal = previous.savedPersonal && editor == null)
                } else {
                    it
                }
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return previous.takeIf { parts != null }
    }

    @Synchronized
    fun pause() {
        stopNumber++
        mutableState.value = state.value.copy(paused = true)
        state.value.messages.forEach { it.reply?.completeExceptionally(MessageQueuePausedException()) }
    }

    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    @Synchronized
    fun resume() {
        mutableState.value = state.value.copy(paused = false)
    }
}

internal fun Conversation.supplementTarget(): SupplementTarget? {
    val node = replyNode ?: return null
    val answer = node.selectedCandidate ?: return null
    val run = answer.execution ?: return null
    if (answer.settlement != null && (answer.settlement?.reason != AssistantStopReason.AWAITING_APPROVAL ||
        answer.calls.values.none { it.isPending })) return null
    return SupplementTarget(node.id, answer.id, run).takeIf(::owns)
}
