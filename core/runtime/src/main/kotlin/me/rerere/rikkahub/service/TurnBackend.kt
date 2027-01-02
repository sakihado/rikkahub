package me.rerere.rikkahub.service

import me.rerere.ai.agent.AgentExecution
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.service.acp.AcpPermission

/** Structured events emitted by a [TurnBackend] and sequentially reduced into the owning session. */
sealed interface TurnEvent {
    data class PreviewUpdated(val message: UIMessage) : TurnEvent

    /** Synchronous write-ahead persistence barrier; must commit before returning to the backend. */
    class StepCheckpointed private constructor(
        private val observation: UIMessage?, val originals: OriginalCheckpoint?,
    ) : TurnEvent {
        constructor(message: UIMessage) : this(message, null)
        constructor(facts: OriginalCheckpoint) : this(null, facts)
        val message get() = checkNotNull(observation)
    }

    data class Retrying(val attempt: RetryAttempt) : TurnEvent

    data class Finished(
        val message: UIMessage,
        val reason: AgentFinishReason,
        val availableToolNames: Set<String> = emptySet(),
    ) : TurnEvent
}

interface TurnEventSink {
    /** Only the currently displayed card can resolve this one-shot answer. */
    fun permission(request: AcpPermission?): kotlinx.coroutines.Deferred<AcpPermission.Option>? = null
    val execution: AgentExecution? get() = null
    fun onProgress(progress: AgentProgress) {}
    suspend fun onEvent(event: TurnEvent)
}

fun interface TurnBackend {
    suspend fun run(messages: List<UIMessage>, sink: TurnEventSink)
}
