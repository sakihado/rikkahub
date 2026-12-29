package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.ApprovalGate.LocalCall
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.core.beforeToolEffect
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Only present inside the executor after the synchronous dispatch checkpoint. Never supplied by a provider. */
class LocalInvocation internal constructor(val replyId: Uuid, val callId: Uuid) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalInvocation>
}

private enum class Lane(val slots: Int) { EXCLUSIVE(1), READ(3), DELEGATE(2) }

private fun LocalCall.lane(): Lane = when {
    call.stepIndex == null || call.outcomeUnknown -> Lane.EXCLUSIVE
    call.approvalState != ToolApprovalState.Auto && call.approvalState != ToolApprovalState.Approved -> Lane.EXCLUSIVE
    definition?.delegation != null -> Lane.DELEGATE
    definition?.isReadOnly == true && definition.parallelRead?.invoke(call.inputAsJson()) == true -> Lane.READ
    else -> Lane.EXCLUSIVE
}

/** Only the caller emits events and commits results; workers never own a message or a FlowCollector. */
internal class ToolBatchExecutor(
    private val parentId: Uuid,
    private val originals: Boolean = false,
    private val onStart: suspend (index: Int, sideEffect: Boolean, runId: Uuid?) -> Unit,
    private val onResult: suspend (index: Int, result: Result) -> Unit,
) {
    class Result(val output: List<UIMessagePart>, val progress: AgentProgress, val finishedAt: Instant? = null)

    suspend fun execute(batch: List<Pair<Int, LocalCall>>) = coroutineScope {
        val active = mutableMapOf<Int, Deferred<Result>>()
        suspend fun commitNext() {
            val (index, result) = select<Pair<Int, Result>> {
                active.forEach { (index, worker) -> worker.onAwait { index to it } }
            }
            active.remove(index)
            onResult(index, result)
        }

        var step: Int? = null
        var lane = Lane.EXCLUSIVE
        for ((index, plan) in batch) {
            val call = plan.call
            val next = plan.lane()
            if (next == Lane.EXCLUSIVE || next != lane || step != call.stepIndex) {
                while (active.isNotEmpty()) commitNext()
            } else if (active.size == next.slots) {
                commitNext()
            }
            lane = next
            step = call.stepIndex
            currentCoroutineContext().ensureActive()
            when (val state = call.approvalState) {
                is ToolApprovalState.Denied -> onResult(index, Result(
                    errorOutput("Tool execution denied by user. Reason: ${state.reason.ifBlank { "No reason provided" }}"),
                    AgentProgress.TOOL_DENIED,
                ))
                is ToolApprovalState.Answered -> onResult(index, Result(
                    listOf(UIMessagePart.Text(state.answer)), AgentProgress.TOOL_ANSWERED,
                ))
                ToolApprovalState.Pending -> error("Tool ${call.toolCallId} is still waiting for approval")
                ToolApprovalState.Auto, ToolApprovalState.Approved -> {
                    check(!call.outcomeUnknown) { "Interrupted tool requires a new decision" }
                    val runId = if (plan.definition?.delegation != null) Uuid.random() else null
                    onStart(index, runId != null || plan.definition?.isReadOnly != true, runId)
                    currentCoroutineContext().ensureActive()
                    suspend fun invoke(): Result {
                        // SQL and earlier siblings can suspend. A previously allowed operation may now be blocked.
                        if (originals) {
                            val latest = ApprovalGate.planLocal(call) { plan.definition }
                            if (latest == null || latest.rejection != null || latest.call.isPending || latest.definition == null) {
                                return Result(errorOutput("Tool unavailable or authorization changed"), AgentProgress.TOOL_DENIED)
                            }
                        }
                        return if (runId == null) runTool(plan) else {
                            withContext(DelegatedRun(parentId, runId)) { runTool(plan) }
                        }
                    }
                    if (lane == Lane.EXCLUSIVE) onResult(index, invoke())
                    else active[index] = async { invoke() }
                }
            }
        }
        while (active.isNotEmpty()) commitNext()
    }

    private suspend fun runTool(plan: LocalCall): Result = try {
        if (originals) runOriginal(plan) else runLegacy(plan)
    } catch (e: ToolFailure) {
        currentCoroutineContext().ensureActive()
        Result(errorOutput(e.hint), AgentProgress.TOOL_FAILED, Clock.System.now())
    }

    private suspend fun runOriginal(plan: LocalCall): Result {
        val definition = checkNotNull(plan.definition)
        val args = beforeToolEffect("Invalid tool arguments; provide a JSON object") {
            json.parseToJsonElement(plan.call.input.ifBlank { "{}" })
        }
        val output = withContext(LocalInvocation(parentId, Uuid.parse(plan.call.approvalId))) {
            // A writer must explicitly report a negative receipt. Any interruption in the opaque
            // effect or receipt path escapes, leaving the durable dispatch open for reconciliation.
            if (definition.isReadOnly) beforeToolEffect("Read failed; check the requested resource and arguments") {
                definition.execute(args)
            } else definition.execute(args)
        }
        return Result(output, AgentProgress.TOOL_RETURNED, Clock.System.now())
    }

    private suspend fun runLegacy(plan: LocalCall): Result = try {
        val definition = checkNotNull(plan.definition) { "Tool ${plan.call.toolName} not found" }
        val args = json.parseToJsonElement(plan.call.input.ifBlank { "{}" })
        val output = definition.execute(args).ifEmpty { listOf(UIMessagePart.Text("(no output)")) }
        Result(output, AgentProgress.TOOL_RETURNED, Clock.System.now())
    } catch (e: CancellationException) {
        throw e
    } catch (e: ToolFailure) {
        throw e
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        Result(errorOutput("[${e.javaClass.name}] ${e.message}\n${e.stackTraceToString()}"),
            AgentProgress.TOOL_FAILED, Clock.System.now())
    }
}
