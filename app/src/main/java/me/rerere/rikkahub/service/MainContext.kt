package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.ContextResearch
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.ContextTrace
import me.rerere.rikkahub.data.ai.context.InputObservation
import me.rerere.rikkahub.data.ai.context.MainInputWindow
import me.rerere.rikkahub.data.ai.context.MainPreparation
import me.rerere.rikkahub.data.ai.context.NoteOrigins
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.ResearchLink
import me.rerere.rikkahub.data.ai.context.ResearchStage
import me.rerere.rikkahub.data.ai.context.ResourcePolicy
import me.rerere.rikkahub.data.ai.context.WorkloadPolicy
import me.rerere.rikkahub.data.ai.context.afterAnswerStep
import me.rerere.rikkahub.data.ai.context.bindUsage
import me.rerere.rikkahub.data.ai.context.committed
import me.rerere.rikkahub.data.ai.context.elapsed
import me.rerere.rikkahub.data.ai.context.observation
import me.rerere.rikkahub.data.ai.context.target
import me.rerere.rikkahub.data.ai.context.windowKey
import me.rerere.rikkahub.data.ai.contextMaterials
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.RetainOnce
import me.rerere.rikkahub.data.model.withRecord

internal class ContextPort(
    val chat: () -> Conversation,
    val reply: () -> Uuid?,
    val step: () -> LiveSupplementStep?,
    val mainInputs: MainInputWindow,
    val observed: () -> InputObservation?,
    val observe: (InputObservation?) -> Unit,
    val status: (String?) -> Unit,
    val reserve: suspend (ContextHistory, String, () -> Unit) -> ContextHistory,
    val checkpoint: suspend (ContextHistory, ConversationContext, () -> Unit, () -> Unit) -> Unit,
)

/** Adapter between a single writer session and the transactional, session-independent planner. */
internal class SessionContext(
    private val session: ContextPort,
    private val turn: ChatTurnContext,
    generateSummary: suspend (ChatTurnContext, List<UIMessage>, String, ContextTrace) -> String,
    private val compressing: String,
    private val onPrepared: (StepRequest, RequestBudget, ContextHistory) -> Unit = { _, _, _ -> },
    private val journal: ((ResearchLink) -> ContextResearch?)? = null,
    resourcePolicy: ResourcePolicy = WorkloadPolicy,
    private val diagnosticTrace: ContextTrace = { _, _ -> },
) {
    private val trace: ContextTrace = { kind, count ->
        turn.scope.research?.timing(kind, count)
        diagnosticTrace(kind, count)
    }
    private var pending = emptySet<RetainOnce>()
    private val selection = MainPreparation(turn.meter, turn.strictInputLimit)
    private val route by lazy { turn.target.routeKey() }

    fun validateBudget() = selection.validate(session.chat().contextState)

    private fun validate(history: ContextHistory) {
        history.requireCurrent(session.chat(), fullBranch = false)
        check(turn.bindingIsCurrent()) { "Conversation environment changed" }
    }

    private val manager = ContextManager(
        provider = turn.providerSetting,
        trace = trace,
        manualModel = turn.model,
        policy = resourcePolicy,
        validate = ::validate,
        manualParams = turn.chatParams(emptyList()),
        meter = turn.meter,
    ) { source, instructions ->
        session.status(compressing)
        try {
            generateSummary(
                turn, source.render(), buildCompressPrompt(instructions, targetTokens = source.summaryTarget), trace,
            )
        } finally {
            session.status(null)
        }
    }

    private fun beginResearch(history: ContextHistory, recovery: Boolean): ContextResearch? {
        if (journal == null) return null
        val candidate = session.reply() ?: return null
        val step = session.step() ?: return null
        val link = ResearchLink(turn.conversationId, candidate, step.executionId, step.stepId, Uuid.random())
        val research = journal(link) ?: return null
        history.noteOrigins = NoteOrigins()
        research.record {
            val policy = history.state.policy
            ResearchEvent.Prepare(10, turn.providerSetting.id, turn.model.id, recovery, policy.enabled,
                policy.triggerTokens.takeIf { it > 0 }, policy.keepRecentAgentSteps, policy.strictInputTokens,
                step.selectedIds.size, policy.allowHandoff, policy.targetPercent, policy.expansionPercent)
        }
        return research
    }

    suspend fun prepare(
        messages: List<UIMessage>,
        rejected: StepRequest?,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): StepRequest {
        turn.scope.research = null
        try {
            return prepareCurrent(messages, rejected, project)
        } catch (error: Exception) {
            turn.scope.research?.result(when {
                error is CancellationException -> ResearchStage.CANCELLED
                error is ContextStateException && error.errorCode == "STALE_MAINTENANCE" -> ResearchStage.STALE
                else -> ResearchStage.BLOCKED
            })
            throw error
        }
    }

    private suspend fun prepareCurrent(
        messages: List<UIMessage>,
        rejected: StepRequest?,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): StepRequest {
        var history = ContextHistory(messages, session.chat().contextState, access = turn.scope.binding.access)
        turn.scope.research = beginResearch(history, rejected != null)
        if (rejected != null && !history.state.policy.enabled) {
            turn.scope.research?.result(ResearchStage.NO_RECOVERY)
            return rejected
        }
        // This is the first point after the *whole* batch, including any later siblings and notices.
        // An input-rejection retry repeats the receipt, never the agent request.
        val agent = if (rejected == null) turn.scope.compaction.take(history) else null
        fun sampleScope() = history.sampleScope(route)
        var outlook = session.mainInputs.outlook(sampleScope(), turn.rates, System.currentTimeMillis())
        suspend fun reserveHandoff(source: String) {
            history = session.reserve(history, source) {
                check(turn.bindingIsCurrent() && history.state.policy.canHandoff)
            }
            validate(history)
        }
        suspend fun evaluate() = manager.prepare(history, { trace("fallback", 1) }, session.observed(),
            rejected = rejected != null, agent = agent, retryReceipt = selection.receipt.takeIf { rejected != null },
            chat = turn.inputSource, research = turn.scope.research, outlook = outlook, reserveHandoff = ::reserveHandoff, project = project)
        val prepared = try {
            try {
                evaluate()
            } catch (stale: ContextStateException) {
                // Only the pre-execution validation can request a policy refresh. Never retry a billed summary
                // or redirect an active agent to another branch.
                val latest = session.chat()
                if (stale.errorCode != "STALE_MAINTENANCE" || !history.matches(latest) ||
                    history.state.policy == latest.contextState.policy) throw stale
                currentCoroutineContext().ensureActive()
                turn.scope.research?.result(ResearchStage.STALE)
                history = history.copy(state = latest.contextState)
                outlook = session.mainInputs.outlook(sampleScope(), turn.rates, System.currentTimeMillis())
                turn.scope.research = beginResearch(history, rejected != null)
                evaluate()
            }
        } catch (e: Exception) {
            trace(if (e is CancellationException) "cancelled" else "blocked", 1)
            throw e
        }
        currentCoroutineContext().ensureActive()
        // Summary generation and candidate measurement can suspend. Do not commit a stale target.
        validate(history)
        // A dynamic tail or new local estimate alone is not a recovery. Returning the rejected
        // request makes the loop surface the original provider error without another dispatch.
        if (rejected != null && !selection.recovered(rejected, history.state, prepared)) {
            turn.scope.research?.result(ResearchStage.NO_RECOVERY, prepared.budget, prepared)
            return rejected
        }
        val result = prepared.record?.let { record ->
            prepared.state.withRecord(record)
        } ?: prepared.state
        if (result != history.state) {
            val start = System.nanoTime()
            session.checkpoint(history, result, {
                turn.scope.research?.result(ResearchStage.COMMITTED, prepared = prepared)
            }) {
                check(turn.bindingIsCurrent()) { "Conversation environment changed" }
                selection.verify(prepared.budget)
            }
            trace("commit_ms", elapsed(start).toInt())
        } else {
            selection.verify(prepared.budget)
        }
        val live = history.copy(state = result)
        pending = live.liveRetain.filterTo(mutableSetOf()) { once ->
            live.units(once.source.messageId).any { it.temporary &&
                (if (once.source.index == -1) it.part is me.rerere.ai.ui.UIMessagePart.Text else it.index == once.source.index) }
        }
        val selected = selection.accept(prepared, result, sampleScope(), outlook, rejected != null, agent != null,
            System.currentTimeMillis())
        turn.scope.research?.let { research ->
            history.noteOrigins?.report(research, history.work)
            research.result(ResearchStage.READY, selected, prepared)
        }
        onPrepared(prepared.request, selected, live)
        return prepared.request.copy(
            windowKey = prepared.budget.bindUsage(live.windowKey(turn.inputSource)),
            estimatedInput = prepared.budget.inputTokens,
            newInputMedia = prepared.budget.newMedia,
        )
    }

    /** Tool results are individual commits. Only provider steps consume a prepared budget or bind NEXT. */
    suspend fun onDurableStep(message: DurableStep) {
        when (message) {
            is DurableStep.Result -> {
                val compaction = turn.scope.compaction
                val stateTool = turn.scope.sessionState
                if (!compaction.awaits(message.callId) && !stateTool.awaits(message.callId)) return
                val history = session.replyHistory(message.replyId)
                if (compaction.awaits(message.callId)) compaction.committed(history.committedReply, history)
                if (stateTool.awaits(message.callId)) {
                    val change = stateTool.committed(history.committedReply, history)
                        ?: error("Session change lost its execution scope")
                    session.checkpoint(history, history.state.copy(work = history.state.work + change),
                        { turn.scope.research?.committed(change) }, {})
                }
                return
            }
            is DurableStep.Response -> Unit
        }
        val step = selection.adopted() ?: return
        // A provider-internal continuation reports its actual last request, not the compiled prefix.
        val bound = message.windowKey != null
        session.observe(step.budget.observation(message.lastUsage.takeIf { bound }))
        session.mainInputs.complete(step.scope, message.stepId, step.budget,
            checkNotNull(step.budget.comparison), message.lastUsage, bound, step.time)?.let { sample ->
            turn.scope.research?.record { ResearchEvent.Sample(message.id, sample.report, sample.reported, sample.cacheRead) }
        }
        message.lastUsage?.reportedInput?.let { trace("provider_input", it) }
        if (pending.isEmpty()) return
        val history = session.replyHistory(message.replyId)
        val next = history.afterAnswerStep(pending)
        if (next != history.state) session.checkpoint(history, next, {}, {})
        pending = emptySet()
    }

    // Regeneration commits in the middle of a conversation. The suffix isn't part of this answer.
    private fun ContextPort.replyHistory(id: Uuid): ContextHistory {
        val chat = chat()
        val index = chat.messageNodes.indexOfFirst { it.selectedId == id }
        check(index >= 0 && reply() == id)
        return ContextHistory(chat.messageNodes.take(index + 1).contextMaterials(), chat.contextState, access = turn.scope.binding.access)
    }
}
