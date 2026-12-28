package me.rerere.rikkahub.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import kotlin.coroutines.CoroutineContext

/**
 * Local model [TurnBackend] driving [runAgent] with a single unbuffered collector.
 *
 * Holds zero DAO, repository, or session write handles: persistence barriers flow out exclusively
 * via synchronous [TurnEvent.StepCheckpointed] events reduced by [TurnEngine].
 */
internal class LocalModelBackendAdapter(
    private val executionContext: CoroutineContext = Dispatchers.IO,
    private val createExecution: (messages: List<UIMessage>) -> Pair<AgentRequest, AgentHooks>,
) : TurnBackend {
    override suspend fun run(messages: List<UIMessage>, sink: TurnEventSink) {
        val (request, hooks) = createExecution(messages)
        val existingParts = request.messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.parts?.size ?: 0
        val availableToolNames = request.tools.mapTo(LinkedHashSet()) { it.name }
        // [FORK-MERGE-POLICY: CHECKPOINTS] Keep synchronous durableHooks + single runAgent collector;
        // drop upstream's flowOn collector & 30s saveTurnCheckpoint (never leave two runAgent loops).
        val durableHooks = object : AgentHooks by hooks {
            override fun onProgress(progress: AgentProgress) {
                hooks.onProgress(progress)
                sink.onProgress(progress)
            }

            override suspend fun onCheckpoint(checkpoint: OriginalCheckpoint) {
                sink.onEvent(TurnEvent.StepCheckpointed(checkpoint))
            }

            override suspend fun onCheckpoint(message: UIMessage) {
                hooks.onCheckpoint(message)
                sink.onEvent(TurnEvent.StepCheckpointed(message))
            }
        }
        withContext(executionContext) {
            runAgent(request.copy(execution = sink.execution), durableHooks).collect { event ->
                when (event) {
                    is AgentEvent.MessageUpdated -> sink.onEvent(TurnEvent.PreviewUpdated(event.message))
                    is AgentEvent.Retrying -> sink.onEvent(TurnEvent.Retrying(event.attempt))
                    is AgentEvent.Finished -> sink.onEvent(
                        TurnEvent.Finished(
                            message = event.message,
                            reason = event.reason,
                            existingParts = existingParts,
                            availableToolNames = availableToolNames,
                        )
                    )
                }
            }
        }
    }
}
