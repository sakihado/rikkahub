package me.rerere.rikkahub.service

import kotlinx.coroutines.currentCoroutineContext
import me.rerere.ai.agent.LocalInvocation
import me.rerere.ai.ui.UIMessagePart
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Installed only around the actual workspace_shell executor. Claim the event *before* the
 * waiter thread starts. Even an unregistered or revoked worker command must not fall through
 * to an ordinary notice that could reopen a different job. */
class CollaborationShell(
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

interface ShellReceipt {
    fun exited(notice: UIMessagePart.Notice?) {}
    /** The task handle identifies the event to withdraw. Only a local read in the
     * issuing reply can also supply evidence for that reply's required result. */
    suspend fun consumed() {}
    fun lost() {}
    data object Ignore : ShellReceipt
}
