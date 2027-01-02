package me.rerere.rikkahub.service.acp

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.RemoteObservation
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.remoteTranscript
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.ai.changeCandidate
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage

/** The remote mirror may refine a previously observed tool. Keep the old permission fence intact. */
internal fun Conversation.observeRemote(nodeId: Uuid, mirror: UIMessage): Conversation {
    check(config?.acp != null)
    val previous = messageNodes.singleOrNull { it.id == nodeId }?.selectedCandidate
    check(previous == null || previous.id == mirror.id)
    val old = previous?.remoteTranscript()?.parts.orEmpty()
    require(mirror.parts.size >= old.size)
    val changes = mirror.parts.indices.filter { old.getOrNull(it) != mirror.parts[it] }.associateWith { mirror.parts[it] }
    val delta = RemoteObservation(changes, mirror.createdAt, mirror.finishedAt, mirror.stopReason)
    return if (previous == null) {
        addCandidate(nodeId, HistoryCandidate.answer(messageNodes.last().selectedId, mirror.id).append(delta))
    } else changeCandidate(nodeId) { it.append(delta) }
}
