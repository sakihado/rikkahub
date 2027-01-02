package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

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
