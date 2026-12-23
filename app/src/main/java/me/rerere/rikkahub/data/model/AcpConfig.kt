package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Null on ordinary chats. Only explicit Android consent may arm a fresh remote session. */
@Serializable
data class AcpConfig(
    val backendId: String = LOCAL,
    val binding: AcpSessionBinding? = null,
    val needsReset: Boolean = false,
) {
    fun invalidated() = copy(binding = null, needsReset = true)

    companion object {
        const val LOCAL = "local-proot:rikka-acp:1"
    }
}

@Serializable
data class AcpSessionBinding(
    val backendId: String,
    val remoteSessionId: String,
    val workspaceFingerprint: String,
    val tailMessageId: Uuid,
)

/** Invalidate at mutation time, even when switching away and back to the same tail. No remote
 * history comparison. Ignore favorite, translation and snapshot enrichment by the persistence layer. */
internal fun Conversation.changedAcpScope(next: Conversation): Boolean {
    if (config?.workspaceId != next.config?.workspaceId || workspaceCwd != next.workspaceCwd ||
        workspaceHostAccess != next.workspaceHostAccess || contextState != next.contextState
    ) return true
    if (messageNodes === next.messageNodes) return false
    if (messageNodes.size != next.messageNodes.size) return true
    return messageNodes.indices.any { index ->
        val a = messageNodes[index]
        val b = next.messageNodes[index]
        if (a === b) return@any false
        a.id != b.id || a.selectIndex != b.selectIndex || a.messages.size != b.messages.size ||
            a.messages.indices.any { i ->
                val old = a.messages[i]
                val new = b.messages[i]
                old !== new && (old.id != new.id || old.role != new.role || old.parts != new.parts || old.stopReason != new.stopReason)
            }
    }
}
