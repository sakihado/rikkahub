package me.rerere.ai.agent

import me.rerere.ai.ui.ReplayQuestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.ToolTermination
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.model.AttemptFailure
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.data.model.ModelAttempt
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.ResponseBlock
import kotlin.uuid.Uuid

/** Reads are scoped to one active reply. No store, authority to select a target, or session write handle. */
interface AgentExecution {
    val start: ExecutionStart
    val replyId: Uuid
    fun candidate(): HistoryCandidate
    suspend fun selectInput(): StepInput
    fun display(): UIMessage
    fun onStepState(stepId: Uuid?, selectedIds: Set<Uuid>, sending: Boolean) {}
}

/** The runtime applies supplements to main request projections, not to the history used for maintenance. */
class StepInput(
    val history: List<UIMessage>,
    val selected: List<PendingSupplement>,
    val project: (List<UIMessage>) -> List<UIMessage>,
)

class OriginalCheckpoint(
    val originals: List<HistoryOriginal>,
    val selected: List<PendingSupplement> = emptyList(),
)

/** Never let a local journal or permission failure enter the provider's network retry policy. */
internal class BarrierFailure(cause: Throwable) : IllegalStateException("Cannot confirm execution", cause)

/** Lives for exactly one generateStep, including network retries and one possible recompilation. */
internal class OriginalStep(
    private val execution: AgentExecution,
    val input: StepInput,
    private val request: AgentRequest,
    private val hooks: AgentHooks,
) {
    private val selectedIds = input.selected.mapTo(linkedSetOf()) { it.input.id }
    private val step = ModelStep(execution.start.id, execution.start.source, input.selected.map { it.input.id })
    private var attempt: ModelAttempt? = null
    private var dispatched = false
    private var received = false
    private var protocolId: String? = null

    init {
        execution.onStepState(step.id, selectedIds, sending = false)
    }

    suspend fun begin(source: ExecutionSource): GenerationBinding {
        val next = ModelAttempt(step.id)
        val first = attempt == null
        attempt = next
        dispatched = false
        received = false
        protocolId = null
        execution.onStepState(step.id, selectedIds, sending = false)
        try {
            check(step.source.sameTarget(source)) { "Model step changed target" }
            val pending = if (first) input.selected else emptyList()
            val facts = if (first) pending.map { it.input } + step + next else listOf(next)
            hooks.onCheckpoint(OriginalCheckpoint(facts, pending))
            request.checkBinding()
            execution.candidate()
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw BarrierFailure(e)
        }
        return GenerationBinding({
            request.checkBinding()
            execution.candidate()
        }, next.usageRecordId, next.id)
    }

    fun dispatch() {
        dispatched = true
        execution.onStepState(step.id, selectedIds, sending = true)
    }

    fun output(id: String? = null) {
        received = true
        if (id != null) protocolId = id
    }

    /** Even cancelled collectors can confirm the failure. No raw exception or response body is stored. */
    suspend fun failed(error: Throwable) = withContext(NonCancellable) {
        execution.onStepState(step.id, selectedIds, sending = false)
        val current = attempt
        val http = error as? HttpException
        val progress = when {
            !dispatched -> AttemptFailure.Progress.NOT_SENT
            received -> AttemptFailure.Progress.OUTPUT_RECEIVED
            http != null -> AttemptFailure.Progress.REJECTED
            else -> AttemptFailure.Progress.OUTCOME_UNKNOWN
        }
        val facts = execution.candidate().originals
        if (current != null && facts.any { it is AttemptFailure && it.attemptId == current.id ||
                it is ModelResponse && it.attemptId == current.id }) return@withContext
        val failed = current ?: ModelAttempt(step.id)
        val failure = AttemptFailure(failed.id, progress, error is CancellationException, http?.rawHttpStatus,
            http?.code?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,96}")) })
        // Preparation failed before any fence. Leave any selected inputs in the inbox for return.
        val records = when {
            facts.any { it.id == failed.id } -> listOf(failure)
            facts.any { it.id == step.id } -> listOf(failed, failure)
            else -> listOf(step.copy(supplements = emptyList()), failed, failure)
        }
        hooks.onCheckpoint(OriginalCheckpoint(records))
    }

    suspend fun accept(response: UIMessage, sent: List<UIMessage>, termination: ToolTermination) {
        var question: ReplayQuestion? = null
        for (message in sent) question = message.advanceQuestion(question)
        val budget = DelegationBudget(execution.candidate(), currentCoroutineContext()[DelegatedRun] != null)
        val blocks = response.parts.map { part ->
            when {
                part !is UIMessagePart.Tool -> ResponseBlock.Content(part)
                !part.isLocallyOwned || part.isExecuted -> ResponseBlock.External(part)
                else -> {
                    val plan = budget.check(checkNotNull(ApprovalGate.planLocal(part) { name -> request.tools.find { it.name == name } }))
                    ResponseBlock.Call(
                        part.toolCallId, part.toolName, part.input, plan.call.isPending, part.metadata,
                        executionScope = part.executionScope, materialSource = part.materialSource, delegation = part.delegation,
                    )
                }
            }
        }
        val accepted = ModelResponse(
            step.id, blocks, response.usage, response.annotations, protocolId, checkNotNull(attempt).id,
            response.lastUsage, response.windowKey, response.estimatedInput, response.newInputMedia,
            replayInput = question?.last, withoutInput = question == null,
            replayGroup = question?.group,
            outputLimit = termination == ToolTermination.TRUNCATED,
            outputRejected = termination == ToolTermination.REJECTED,
        )
        hooks.onCheckpoint(OriginalCheckpoint(listOf(accepted)))
    }
}
