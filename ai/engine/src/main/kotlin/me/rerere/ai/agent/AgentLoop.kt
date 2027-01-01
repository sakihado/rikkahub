package me.rerere.ai.agent

import kotlin.time.Clock
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.CallDispatch
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.tool
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.sum
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.ToolTermination
import me.rerere.ai.provider.executionSource
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.provider.toolTermination
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.CitationScope
import me.rerere.ai.ui.ContinuationUsage
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.committedAnnotations
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.hasCompleteCall
import me.rerere.ai.ui.projectParts
import me.rerere.ai.util.isInputRejection

private class TruncatedToolStep(val preview: UIMessage) : RuntimeException()

private class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    private val events: FlowCollector<AgentEvent>,
) {
    private val execution = request.execution
    private var originalStep: OriginalStep? = null
    private val binding = GenerationBinding(request.checkBinding)
    private val history: List<UIMessage>

    // 本轮的助手消息；新的一轮在第一次请求模型时才创建
    private var message: UIMessage?

    init {
        val last = request.messages.lastOrNull()
        if (execution != null) {
            history = request.messages
            message = execution.display()
        } else if (last?.role == MessageRole.ASSISTANT) {
            require(last.committedPartCount == null || last.committedPartCount == last.parts.size) {
                "Discard the uncommitted preview before continuing this reply"
            }
            history = request.messages.dropLast(1)
            message = last
        } else {
            history = request.messages
            message = null
        }
    }

    suspend fun run() {
        var steps = 0
        while (true) {
            val current = message
            var toolsExecuted = false
            val pendingBatch = if (execution == null) current?.parts?.any { it.needsLocalHandling() } == true
                else execution.candidate().calls.values.any { it.open }
            if (pendingBatch) {
                val batch = if (execution == null) planTools(checkNotNull(current)) else originalBatch(execution)
                val pending = batch.mapNotNullTo(LinkedHashSet()) { (_, plan) ->
                    plan.call.takeIf { it.isPending }?.approvalId
                }
                if (pending.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(pending))
                if (execution == null) executeTools(batch) else executeOriginals(execution, batch)
                toolsExecuted = true
            } else if (current != null && steps > 0) {
                return finish(AgentFinishReason.Completed)
            }
            if (steps == request.maxSteps) return finish(AgentFinishReason.StepLimitReached)
            // 只在刚执行完工具时问：接着一条已经执行完的消息继续时不问，否则暂停之后再运行又会立刻暂停
            if (toolsExecuted && hooks.shouldPause(checkNotNull(message))) return finish(AgentFinishReason.Paused)
            try {
                generateStep()
            } catch (e: TruncatedToolStep) {
                message = e.preview
                return finish(AgentFinishReason.Truncated)
            }
            steps++
        }
    }

    private suspend fun planTools(current: UIMessage): List<Pair<Int, ApprovalGate.LocalCall>> {
        // Use the durable reply, not a mutable runtime counter: approving a batch recreates the backend.
        val budget = DelegationBudget(current, currentCoroutineContext()[DelegatedRun] != null)
        val batch = current.parts.mapIndexedNotNull { index, part ->
            if (part !is UIMessagePart.Tool) return@mapIndexedNotNull null
            val plan = ApprovalGate.planLocal(part) { name -> request.tools.find { it.name == name } }
                ?: return@mapIndexedNotNull null
            index to budget.check(plan)
        }
        val parts = current.parts.toMutableList()
        var hasRejections = false
        batch.forEach { (index, plan) ->
            val blocked = plan.rejection
            parts[index] = if (blocked == null) plan.call else {
                hasRejections = true
                hooks.onProgress(AgentProgress.TOOL_DENIED)
                // Persist the rejection even if another call is awaiting an answer. No executor
                // ran, and an earlier unknown outcome must remain unknown.
                plan.call.copy(
                    approvalState = ToolApprovalState.Denied(blocked.reason),
                    output = blocked.output ?: errorOutput(blocked.reason),
                )
            }
        }
        if (parts != current.parts) {
            val planned = current.copy(parts = parts)
            if (hasRejections) checkpoint(planned) else update(planned)
        }
        return batch.filter { (_, plan) -> plan.rejection == null }
    }

    private suspend fun generateStep() {
        appendPendingParts()
        val selected = execution?.let { OriginalStep(it, it.selectInput(), request, hooks) }
        originalStep = selected
        try {
            generateStep(selected)
        } catch (failure: Throwable) {
            selected?.failed(failure)
            throw failure
        } finally {
            originalStep = null
            execution?.onStepState(null, emptySet(), sending = false)
        }
    }

    private suspend fun generateStep(selected: OriginalStep?) {
        // A v2 stream assembles a single response. Never copy the already committed answer into it.
        val current = if (execution == null) message else UIMessage(
            id = execution.replyId, role = MessageRole.ASSISTANT, parts = emptyList(), committedPartCount = 0,
        )
        hooks.onProgress(AgentProgress.PREPARING_INPUT)
        val messages = if (selected != null) selected.input.history else if (current == null) history else history + current
        var step = if (selected != null) checkNotNull(hooks.prepareStep(selected.input, null)) else hooks.prepareStep(messages)
        val base = current ?: UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            committedPartCount = 0,
        )
        var received = false
        var outputLimit = false
        suspend fun send(retry: RetryPolicy): Pair<UIMessage, ExecutionSource> {
            // Both projections use the original executor table, even if a hook supplies other tools.
            val params = if (step.params.tools === request.tools) step.params else step.params.copy(tools = request.tools)
            val outbound = step.copy(messages = step.messages.withoutToolMirrors(), params = params)
            val source = request.providerSetting.executionSource(params.model, params.customHeaders)
            val (output, reason) = if (request.stream) {
                stream(outbound, base, source, retry) { received = true }
            } else {
                generate(outbound, base, source, retry) { received = true }
            }
            // A terminal refusal is not a network failure. Do this outside the network
            // retry, before finishStep can save media or the step can acquire local calls.
            val termination = request.providerSetting.requestProtocol().toolTermination(reason)
            checkToolTermination(output, base, reason, termination)
            outputLimit = termination == ToolTermination.TRUNCATED
            return output to source
        }
        val (generated, source) = try {
            send(request.retry)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (received || !error.isInputRejection()) throw error
            // Stay inside this step. No second pending-parts drain, tool planning or checkpoint.
            hooks.onProgress(AgentProgress.PREPARING_INPUT)
            if (selected != null) selected.failed(error)
            val replacement = (if (selected != null) hooks.prepareStep(selected.input, step)
                else hooks.prepareStep(messages, step)) ?: throw error
            if (replacement.params.model != step.params.model ||
                replacement.messages.withoutToolMirrors() == step.messages.withoutToolMirrors()) throw error
            step = replacement
            send(RetryPolicy.NONE)
        }
        val finished = hooks.finishStep(generated, newPartsFrom = base.parts.size)
        check(finished.id == base.id && finished.parts.size >= base.parts.size &&
            base.parts.indices.all { finished.parts[it] == base.parts[it] }) { "Step changed the committed prefix" }
        val parts = finished.parts.mapIndexed { index, part ->
            if (index < base.parts.size || part !is UIMessagePart.Tool) part else {
                if (execution != null && (!part.isLocallyOwned || part.isExecuted)) return@mapIndexed part
                if (part.isLocallyOwned) {
                    require(part.hasCompleteCall()) { "Invalid tool arguments JSON for ${part.toolName}" }
                }
                val definition = if (part.isLocallyOwned) request.tools.find { it.name == part.toolName } else null
                val policy = definition?.delegation
                val call = if (policy == null) part.copy(delegation = null) else part.copy(
                    delegation = DelegationStamp(
                        scope = policy.binding(finished.id, part),
                        modelLabel = policy.modelLabel,
                        workspaceRef = policy.workspaceRef,
                    ),
                    output = emptyList(), outcomeUnknown = false, startedAt = null, finishedAt = null,
                )
                // Neither a provider nor an imported tool result can issue a local approval.
                call.copy(
                    executionScope = definition?.executionScope, materialSource = definition?.materialSource,
                    stepIndex = generated.stepCount,
                    approvalState = if (part.isLocallyOwned) ToolApprovalState.Auto else part.approvalState,
                    retired = false,
                    interactionId = null,
                    followingPartCount = finished.parts.asSequence().drop(index + 1).takeWhile { it !is UIMessagePart.Tool }.count(),
                )
            }
        }
        // Only the validated, transformed suffix becomes history. Neither a retry nor an
        // in-place approval/result checkpoint is a new source of assistant parts.
        val fresh = parts.subList(base.parts.size, parts.size)
        val hasOutput = fresh.any { it.hasModelOutput() }
        val previousLinks = base.committedAnnotations()
        val links = if (!hasOutput || generated.annotations.size <= base.annotations.size) previousLinks else {
            val scope = CitationScope(base.parts.size, parts.size)
            previousLinks + generated.annotations.drop(base.annotations.size).map { link ->
                when (link) {
                    is UIMessageAnnotation.UrlCitation -> link.copy(scope = scope)
                }
            }
        }
        val accepted = finished.copy(
            parts = parts, annotations = links, committedPartCount = parts.size, finishedAt = now(),
            executionSegments = if (hasOutput) base.segmentsThrough(parts.size, source, step) else base.executionSegments,
            outputStart = base.parts.size,
            // An empty finish has no source range to calibrate. Preserve its actual usage,
            // but never attribute it to the last nonempty segment.
            emptyRequestSource = source.takeIf { !hasOutput },
            lastUsage = generated.lastUsage,
            windowKey = generated.windowKey.takeIf { hasOutput },
            estimatedInput = generated.estimatedInput.takeIf { hasOutput },
            newInputMedia = hasOutput && generated.newInputMedia,
            stopReason = if (fresh.any { it.needsLocalHandling() }) AssistantStopReason.RUNNING else AssistantStopReason.COMPLETED,
        )
        if (selected == null) checkpoint(accepted) else {
            selected.accept(accepted, step.messages, outputLimit)
            message = checkNotNull(execution).display()
        }
    }

    // 续写普通回复时最后一个 part 不是执行完的工具或通知，这时追加会把续写变成新的一轮
    private suspend fun appendPendingParts() {
        val current = message
        if (execution == null && current != null && !current.parts.lastOrNull().isModelsTurn()) return
        val parts = hooks.pendingParts()
        if (parts.isEmpty()) return
        if (execution != null) {
            hooks.onCheckpoint(OriginalCheckpoint(listOf(HistoryInput(InputOrigin.Runtime, parts))))
            message = execution.display()
            return
        }
        val base = current ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        checkpoint(base.copy(parts = base.parts + parts, committedPartCount = base.parts.size + parts.size,
            stopReason = AssistantStopReason.RUNNING))
    }

    private suspend fun retryNetwork(attempt: RetryAttempt) {
        if (attempt.cause is BarrierFailure || attempt.cause.isInputRejection()) throw attempt.cause
        originalStep?.failed(attempt.cause)
        events.emit(AgentEvent.Retrying(attempt))
    }

    private suspend fun stream(
        step: StepRequest,
        base: UIMessage,
        source: ExecutionSource,
        retry: RetryPolicy,
        received: () -> Unit,
    ): Pair<UIMessage, String?> {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始（merge 只适合同一次请求内的快照），再与之前的步骤累加。
        val stepStart = UIMessage(id = base.id, role = MessageRole.ASSISTANT, parts = emptyList(), annotations = base.annotations)
        return try {
            withRetry(retry, onRetry = ::retryNetwork) {
                // 每次重试都从本步开始时的消息重新合并，不会把重试的响应接在已经展示的半截回复后面；
                // 各次尝试共用同一个消息 id，调用方直接覆盖即可。
                val handler = StreamChunkHandler(step.params.model)
                var attempt = stepStart
                var finish: StreamChunk.Finish? = null
                fun combined() = base.copy(
                    parts = base.parts + attempt.parts,
                    annotations = attempt.annotations,
                    usage = attempt.usage, finishedAt = attempt.finishedAt, stopReason = AssistantStopReason.RUNNING,
                )
                var firstChunk: TimeMark? = null
                val attemptBinding = beforeDispatch(source)
                withContext(attemptBinding) {
                    request.provider.streamText(request.providerSetting, step.messages, step.params)
                }.flowOn(attemptBinding).collect { chunk ->
                    try {
                        // EOF may synthesize an incomplete Finish even on an entirely empty socket.
                        if (firstChunk == null && chunk is StreamChunk.Finish && !chunk.protocolCompleted) return@collect
                        if (firstChunk == null) {
                            received()
                            hooks.onProgress(AgentProgress.FIRST_CHUNK)
                        }
                        val mark = firstChunk ?: TimeSource.Monotonic.markNow().also { firstChunk = it }
                        originalStep?.output((chunk as? StreamChunk.Finish)?.responseId)
                        if (chunk is StreamChunk.Finish) finish = chunk
                        attempt = handler.handle(listOf(attempt), chunk).single()
                        preview(combined().withStepStats(base, mark.elapsedNow()), base, source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // 合并失败或下游处理失败都不是网络故障，不能重放模型请求
                        throw StreamChunkHandlingException(e)
                    }
                }
                if (finish?.protocolCompleted != true) throw java.io.EOFException("Incomplete model response")
                val result = combined().withStepStats(base, firstChunk?.elapsedNow() ?: Duration.ZERO, step, finish.continuation)
                result to finish.finishReason
            }
        } catch (e: StreamChunkHandlingException) {
            throw e.cause
        }
    }

    private suspend fun generate(
        step: StepRequest,
        base: UIMessage,
        source: ExecutionSource,
        retry: RetryPolicy,
        received: () -> Unit,
    ): Pair<UIMessage, String?> {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        val result = withRetry(retry, onRetry = ::retryNetwork) {
            requestMark = TimeSource.Monotonic.markNow()
            val attemptBinding = beforeDispatch(source)
            withContext(attemptBinding) { request.provider.generateText(request.providerSetting, step.messages, step.params) }
                .also { originalStep?.output(it.id) }
        }
        received()
        val requestTime = requestMark.elapsedNow()
        hooks.onProgress(AgentProgress.PROVIDER_RESULT)
        // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
        val generated = base.copy(
            parts = base.parts + result.message.finishReasoning().parts,
            annotations = (base.annotations + result.message.annotations).distinct(),
            usage = result.usage,
        ).withStepStats(base, requestTime, step, result.continuation)
        preview(generated, base, source)
        return generated to result.finishReason
    }

    private suspend fun beforeDispatch(source: ExecutionSource): GenerationBinding {
        val attempt = originalStep
        val checked = if (attempt == null) binding.also { request.checkBinding() } else attempt.begin(source)
        hooks.onProgress(AgentProgress.PROVIDER_CALL)
        currentCoroutineContext().ensureActive()
        attempt?.dispatch()
        return checked
    }

    private fun checkToolTermination(result: UIMessage, base: UIMessage, reason: String?, termination: ToolTermination) {
        if (result.parts.subList(base.parts.size, result.parts.size).none { it.needsLocalHandling() }) return
        when (termination) {
            ToolTermination.COMPLETE -> Unit
            ToolTermination.REJECTED -> error("Model did not complete tool generation: ${reason?.take(80)}")
            ToolTermination.TRUNCATED -> throw TruncatedToolStep(base.copy(
                parts = result.parts, finishedAt = result.finishedAt, committedPartCount = base.parts.size,
            ))
        }
    }

    /** Batch slots are transient. All durable joins, including reverse-order receipts, use local IDs. */
    private suspend fun originalBatch(run: AgentExecution): List<Pair<Int, ApprovalGate.LocalCall>> {
        val candidate = run.candidate()
        val budget = DelegationBudget(candidate, currentCoroutineContext()[DelegatedRun] != null)
        val ordinal = candidate.originals.count { it is ModelResponse }
        return candidate.calls.values.filter { it.open }.mapIndexedNotNull { index, call ->
            val plan = budget.check(checkNotNull(ApprovalGate.planLocal(call.tool(ordinal)) { name ->
                request.tools.find { it.name == name }
            }))
            val denied = plan.rejection
            if (denied != null) {
                val outcome = if (denied.invalidInput) LocalResult.Outcome.FAILED else LocalResult.Outcome.DENIED
                hooks.onCheckpoint(OriginalCheckpoint(listOf(LocalResult(call.declaration.id, outcome,
                    denied.output ?: errorOutput(denied.reason)))))
                null
            } else {
                check(!plan.call.isPending || call.isPending) { "Approval requirements changed" }
                index to plan
            }
        }
    }

    private suspend fun executeOriginals(run: AgentExecution, batch: List<Pair<Int, ApprovalGate.LocalCall>>) {
        val plans = batch.toMap()
        fun id(index: Int) = Uuid.parse(plans.getValue(index).call.approvalId)
        ToolBatchExecutor(run.replyId, originals = true,
            onStart = { index, _, delegate ->
                val callId = id(index)
                hooks.onCheckpoint(OriginalCheckpoint(listOf(CallDispatch(run.start.id, callId, delegate))))
                check(run.candidate().calls.getValue(callId).dispatch?.executionId == run.start.id)
                hooks.onProgress(AgentProgress.TOOL_STARTED)
            },
            onResult = { index, result ->
                val outcome = when (result.progress) {
                    AgentProgress.TOOL_DENIED -> LocalResult.Outcome.DENIED
                    AgentProgress.TOOL_FAILED -> LocalResult.Outcome.FAILED
                    else -> LocalResult.Outcome.SUCCESS
                }
                hooks.onCheckpoint(OriginalCheckpoint(listOf(LocalResult(id(index), outcome, result.output))))
                hooks.onProgress(result.progress)
            },
        ).execute(batch)
        message = run.display()
    }

    private suspend fun executeTools(batch: List<Pair<Int, ApprovalGate.LocalCall>>) {
        ToolBatchExecutor(
            parentId = checkNotNull(message).id,
            onStart = { index, sideEffect, runId ->
                updateTool(index, persist = sideEffect) {
                    val stamp = it.delegation
                    it.copy(
                        startedAt = Clock.System.now(), finishedAt = null, outcomeUnknown = sideEffect,
                        delegation = if (runId == null) stamp else checkNotNull(stamp).copy(starts = stamp.starts + 1, runId = runId),
                    )
                }
                hooks.onProgress(AgentProgress.TOOL_STARTED)
            },
            onResult = { index, result ->
                hooks.onProgress(result.progress)
                updateTool(index, persist = true) {
                    it.copy(
                        output = result.output,
                        outcomeUnknown = false,
                        finishedAt = result.finishedAt ?: it.finishedAt,
                    )
                }
            },
        ).execute(batch)
    }

    private suspend fun updateTool(index: Int, persist: Boolean, transform: (UIMessagePart.Tool) -> UIMessagePart.Tool) {
        val current = checkNotNull(message)
        // This reply's part order is fixed during dispatch; mirrored calls may reuse an id.
        val parts = current.parts.toMutableList().apply { this[index] = transform(this[index] as UIMessagePart.Tool) }
        val updated = current.copy(parts = parts)
        if (persist) checkpoint(updated) else update(updated)
    }

    private suspend fun checkpoint(updated: UIMessage) {
        update(updated)
        hooks.onCheckpoint(updated)
    }

    private suspend fun update(updated: UIMessage) {
        message = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, base: UIMessage, source: ExecutionSource) {
        // Keep the first streaming avatar before there is a segment. Neither the hint nor
        // the attempt's statistics may enter the confirmed prefix on cancellation.
        val visible = hooks.previewStep(generating, base.parts.size).copy(
            previewSource = source, emptyRequestSource = null,
            stepCount = base.stepCount, outputStart = base.parts.size, lastUsage = null,
        )
        events.emit(AgentEvent.MessageUpdated(visible))
    }

    private suspend fun finish(reason: AgentFinishReason) {
        val stop = when (reason) {
            AgentFinishReason.Completed -> AssistantStopReason.COMPLETED
            AgentFinishReason.StepLimitReached -> AssistantStopReason.STEP_LIMIT
            AgentFinishReason.Truncated -> AssistantStopReason.TRUNCATED
            is AgentFinishReason.AwaitingApproval -> AssistantStopReason.AWAITING_APPROVAL
            AgentFinishReason.Paused -> AssistantStopReason.RUNNING
        }
        events.emit(AgentEvent.Finished(checkNotNull(message).copy(stopReason = stop), reason))
    }
}

/** Remote evidence is not a local provider call/result. Project before measurement, guard again at dispatch. */
fun List<UIMessage>.withoutToolMirrors(): List<UIMessage> {
    if (none { message -> message.parts.any { it.isToolMirror() } }) return this
    return mapNotNull { message ->
        if (message.parts.none { it.isToolMirror() }) return@mapNotNull message
        val visible = message.parts.indices.filterNot { message.parts[it].isToolMirror() }
        if (visible.isEmpty()) null else message.projectParts(visible.map(message.parts::get), visible::get)
    }
}

private fun UIMessagePart.isToolMirror() = this is UIMessagePart.Tool && !isLocallyOwned

private fun UIMessagePart.needsLocalHandling() =
    this is UIMessagePart.Tool && needsLocalHandling

private fun UIMessagePart?.isModelsTurn() =
    (this is UIMessagePart.Tool && (isExecuted || retired)) || this is UIMessagePart.Notice

internal fun errorOutput(error: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject { put("error", error) }.toString()))

// 把本步的 usage 和生成耗时累加到之前步骤的统计上；接收者只带本步的 usage
private fun UIMessage.withStepStats(
    stepBase: UIMessage,
    stepTime: Duration,
    step: StepRequest? = null,
    continuation: ContinuationUsage? = null,
): UIMessage = copy(
    usage = stepBase.usage.sum(usage)?.let { total ->
        if (usage == null || (stepBase.usage == null && (stepBase.stepCount ?: 0) > 0)) {
            total.copy(partial = true, details = null)
        } else total
    },
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
    lastUsage = if (continuation == null) usage else continuation.lastRequest,
    // A provider-internal continuation has a different input than the step we measured.
    windowKey = step?.windowKey.takeIf { continuation == null },
    estimatedInput = step?.estimatedInput.takeIf { continuation == null },
    newInputMedia = continuation == null && step?.newInputMedia == true,
    stepCount = (stepBase.stepCount ?: 0) + 1,
)

private fun UIMessage.segmentsThrough(end: Int, source: ExecutionSource, step: StepRequest): List<ExecutionSegment> {
    val anchor = step.messages.lastOrNull { it.isReplayInput }?.id
    val last = executionSegments.lastOrNull()
    if (last != null && last.intact && last.matchesAnchor(anchor) && last.source.sameTarget(source) &&
        last.endExclusive in 0..parts.size &&
        (last.endExclusive until parts.size).all { parts[it] is UIMessagePart.Notice }) {
        return executionSegments.dropLast(1) + last.copy(endExclusive = end)
    }
    // The same source can start another protocol range after a changed question or an edit.
    return executionSegments + ExecutionSegment(parts.size, end, source, userAnchor = anchor, noUserAnchor = anchor == null)
}

// Empty signed placeholders are real protocol content; empty stream starts are not.
private fun UIMessagePart.hasModelOutput() = when (this) {
    is UIMessagePart.Notice -> false
    is UIMessagePart.Text -> text.isNotEmpty() || !metadata.isNullOrEmpty()
    is UIMessagePart.Reasoning -> reasoning.isNotEmpty() || !metadata.isNullOrEmpty()
    is UIMessagePart.Image -> url.isNotEmpty() || !metadata.isNullOrEmpty()
    else -> true
}

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
