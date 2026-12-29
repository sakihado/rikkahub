package me.rerere.rikkahub.data.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.InstantSerializer
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import java.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    val customSystemPrompt: String? = null,
    val modeInjectionIds: Set<Uuid> = emptySet(),
    val lorebookIds: Set<Uuid> = emptySet(),
    // Mixed-role history is private. A null scope never means "all assistants".
    val dataScopeId: Uuid? = assistantId,
    @Transient private val originalConfig: String? = null,
    // Null only for uninitialized or legacy rows.
    val config: ConversationConfig? = null,
    val contextState: ConversationContext = ConversationContext(),
    // Absolute path inside the workspace rootfs
    val workspaceCwd: String? = null,
    // 全局文件夹归属；沿用 folderId 线格式，null 表示未加入文件夹
    val folderId: Uuid? = null,
    @Transient
    val newConversation: Boolean = false,
    // 列表查询带出的最后一条消息摘要，只读；保存时会按 messageNodes 重新计算，不读这个字段
    @Transient
    val preview: String = "",
) {
    /** Pass a damaged row through unchanged. Never use this as an effective selection. */
    fun originalConfigForStorage(): String? = originalConfig

    val activeCustomSystemPrompt: String?
        get() = customSystemPrompt?.takeIf { config?.overrides?.systemPrompt == true && it.isNotBlank() }

    val workspaceHostAccess get() = config?.workspaceHostAccess == true

    /**
     *  当前选中的 message
     */
    val currentMessages
        get(): List<UIMessage> {
            return messageNodes.map { node -> node.currentMessage }
        }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node ->
            node.candidates?.any { it.id == messageId } ?: node.messages.any { it.id == messageId }
        }
    }

    fun updateCurrentMessages(messages: List<UIMessage>): Conversation {
        val newNodes = this.messageNodes.toMutableList()

        messages.forEachIndexed { index, message ->
            val node = newNodes
                .getOrElse(index) { message.toMessageNode() }

            val newMessages = node.messages.toMutableList()
            var newMessageIndex = node.selectIndex
            if (newMessages.any { it.id == message.id }) {
                newMessages[newMessages.indexOfFirst { it.id == message.id }] = message
            } else {
                newMessages.add(message)
                newMessageIndex = newMessages.lastIndex
            }

            val newNode = node.copy(
                messages = newMessages,
                selectIndex = newMessageIndex
            )

            // 更新newNodes
            if (index > newNodes.lastIndex) {
                newNodes.add(newNode)
            } else {
                newNodes[index] = newNode
            }
        }

        return this.copy(
            messageNodes = newNodes
        )
    }

    /**
     * 写入一条消息：[nodeId] 节点里已有同 id 的消息就原地替换（不改变选中的分支），否则作为新分支加入并选中；
     * 节点不存在时追加到末尾。按节点 id 而不是下标定位，生成期间别的节点被增删、分支被切换，回复也不会写错位置。
     */
    fun upsertMessage(nodeId: Uuid, message: UIMessage): Conversation {
        // 生成中的回复几乎总在最后一个节点
        val index = messageNodes.indexOfLast { it.id == nodeId }
        if (index == -1) {
            return copy(messageNodes = messageNodes + MessageNode(id = nodeId, messages = listOf(message)))
        }
        val node = messageNodes[index]
        val existing = node.messages.indexOfFirst { it.id == message.id }
        val updated = if (existing == -1) {
            node.copy(messages = node.messages + message, selectIndex = node.messages.size)
        } else {
            node.copy(messages = node.messages.toMutableList().also { it[existing] = message })
        }
        return copy(messageNodes = messageNodes.toMutableList().also { it[index] = updated })
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = DEFAULT_ASSISTANT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }
}

/** One representation per node. Old constructors and copies cannot write a projection back over originals. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class MessageNode(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val candidates: List<HistoryCandidate>? = null,
    val id: Uuid = Uuid.random(),
    @SerialName("messages") @EncodeDefault(EncodeDefault.Mode.NEVER) private val aggregate: List<UIMessage>? = null,
    val selectIndex: Int = 0,
    @Transient val isFavorite: Boolean = false,
) {
    init {
        require((candidates == null) != (aggregate == null))
        if (candidates != null) {
            require(selectIndex in candidates.indices)
            require(candidates.all { it.isAnswer == candidates.first().isAnswer })
            require(candidates.distinctBy { it.id }.size == candidates.size)
        }
    }

    constructor(
        id: Uuid = Uuid.random(),
        messages: List<UIMessage>,
        selectIndex: Int = 0,
        isFavorite: Boolean = false,
    ) : this(null, id, messages, selectIndex, isFavorite)

    fun copy(
        messages: List<UIMessage>,
        id: Uuid = this.id,
        selectIndex: Int = this.selectIndex,
        isFavorite: Boolean = this.isFavorite,
    ): MessageNode {
        require(candidates == null) { "Cannot replace original history with a projected reply" }
        return MessageNode(id, messages, selectIndex, isFavorite)
    }

    // A streaming frame reuses unchanged nodes. Do not rebuild their response joins on each token.
    private val cards by lazy { candidates?.map { candidate -> lazy { candidate.displayMessage() } } }
    val messages: List<UIMessage> get() = aggregate ?: checkNotNull(cards).map { it.value }

    val selectedId get() = candidates?.get(selectIndex)?.id ?: currentMessage.id

    val currentMessage get() = if (candidates != null) {
        checkNotNull(cards)[selectIndex].value
    } else if (messages.isEmpty() || selectIndex !in messages.indices) {
        throw IllegalStateException(
            "MessageNode has no valid current message: messages.size=${messages.size}, selectIndex=$selectIndex"
        )
    } else {
        messages[selectIndex]
    }

    val role get() = if (candidates == null) messages.firstOrNull()?.role ?: MessageRole.USER else currentMessage.role

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}
