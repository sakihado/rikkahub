package me.rerere.rikkahub.service

import kotlinx.coroutines.currentCoroutineContext
import me.rerere.ai.agent.LocalInvocation
import me.rerere.ai.ui.UIMessagePart
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/** Installed only around the actual workspace_shell executor. Claim the event *before* the
 * waiter thread starts. Even an unregistered or revoked worker command must not fall through
 * to an ordinary notice that could reopen a different job. */
internal class CollaborationShell(
    private val register: (LocalInvocation, String) -> ShellReceipt?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CollaborationShell> {
        suspend fun claim(task: String): ShellReceipt? {
            val context = currentCoroutineContext()
            val route = context[Key] ?: return null
            return context[LocalInvocation]?.let { route.register(it, task) } ?: ShellReceipt.Ignore
        }
    }
}

internal interface ShellReceipt {
    fun exited(notice: UIMessagePart.Notice?) {}
    /** The task handle identifies the event to withdraw. Only a local read in the
     * issuing reply can also supply evidence for that reply's required result. */
    suspend fun consumed() {}
    fun lost() {}
    data object Ignore : ShellReceipt
}

/** Task identity is issued by the shell manager, never parsed out of a tool result/notice.
 * The version is a model-supplied reference for review, not a claim that CI actually passed. */
internal class ShellDependency(val task: String, val reply: Uuid, val call: Uuid) {
    var version: String? = null
    var notice: UIMessagePart.Notice? = null
    var lost = false
    var readCall: Uuid? = null
    val withdrawn get() = lost || readCall != null
    var wakeId: Uuid? = null
    val scheduled get() = wakeId != null

    fun inputPart(): UIMessagePart.Notice {
        val event = checkNotNull(notice)
        val reference = version ?: return event
        return event.copy(text = "Required background result $task ($reference). Verify the actual version and outcome.\n${event.text}")
    }
}
