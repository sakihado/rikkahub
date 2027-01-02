package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.usageStorage
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.rikkahub.data.model.AttemptFailure
import me.rerere.rikkahub.data.model.CallDispatch
import me.rerere.ai.agent.StepInput
import me.rerere.rikkahub.data.ai.forStep
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelAttempt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.file.Files
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.service.ContextJournal
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.LocalTurnBinding
import me.rerere.rikkahub.data.ai.compressionContext
import me.rerere.rikkahub.data.ai.compressionInputs
import me.rerere.rikkahub.data.ai.dispatchCompression
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.retryPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.LocalModelBackendAdapter
import me.rerere.rikkahub.service.PreparedTurn
import me.rerere.rikkahub.service.SessionContext
import me.rerere.rikkahub.service.contextPort
import me.rerere.rikkahub.service.TurnEngine
import me.rerere.rikkahub.service.runBaseline
import me.rerere.rikkahub.service.TurnOutcome
import me.rerere.rikkahub.service.manualPlan
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/**
 * C01 offline baseline suite.
 *
 * Establishes reproducible pre-refactor behavior and deterministic metrics across:
 * - Two 24-step long loops (backlog vs sliding-one-batch-per-step) under unmanaged, current auto,
 *   and test-only fixed-watermark comparators.
 * - Composite long session mixing server search + local calls, already-referenced large-arg scripts,
 *   and recent investigation (idle preview vs full compiled API request).
 * - C03.1 anti-examples (mixed server/local + non-replayed thought, staged parallel trim, append
 *   causing folded batches to re-enter).
 * - Per-item reference cost scaling in a design discussion (N = 10, 50, 200).
 * - Read-only investigation interrupted before next inference and resumed on a foreign model that
 *   cannot replay prior thinking (with vs without working-memory notes).
 * - Real end-to-end pipeline parity (TurnEngine + SessionContext + rejection retry + manual preview +
 *   ContextCommands + toolless compression).
 *
 * Re-run via:
 * `./tools/fast-check.sh app --tests '*ContextBaselineTest'`
 */
class ContextBaselineTest {
    private var originals = false
    // Hash the actual bodies in dispatch order. Never retain or normalize the payloads.
    private val outboundDigests = mutableListOf<String>()
    private suspend fun capture(provider: ProviderSetting, step: StepRequest) =
        ContextBaselineWorkloads.captureWireBody(provider, step).also { outboundDigests += fingerprint(it) }

    private fun ContextHistory.sample() = if (originals) originalWorkload(original, state) else this
    private fun Conversation.sample() = if (originals) originalWorkload() else this

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    @Serializable
    internal data class BaselineSnapshot(
        val longLoopBacklog: Map<String, ContextBaselineWorkloads.LongLoopMetrics>,
        val longLoopSliding: Map<String, ContextBaselineWorkloads.LongLoopMetrics>,
        val compositeSession: CompositeMetrics,
        val c031MixedServerAndThought: Map<String, MixedTrimMetrics>,
        val c031StagedParallelTrim: StagedTrimMetrics,
        val c031AppendRestoresFolded: AppendFoldMetrics,
        val perItemReferenceScaling: List<ReferenceScaleMetrics>,
        val investigationHandoff: Map<String, InvestigationHandoffMetrics>,
        val endToEndParity: EndToEndParityMetrics,
    )

    @Serializable
    data class CompositeMetrics(
        val idlePreviewBeforeTokens: Int,
        val idlePreviewEstimatedNetTokens: Long,
        val idlePreviewRemainingTokens: Long,
        val idlePreviewTargetCount: Int,
        val idlePreviewRequiresModel: Boolean,
        val idleDecisionCounts: Map<String, Int>,
        val compiledInputTokens: Int,
        val compiledToolInputTokens: Long,
        val compiledToolOutputTokens: Long,
        val compiledReferenceTokens: Long,
        val compiledBodyTokens: Long,
        val compiledPromptsAndMemoryTokens: Long,
        val compiledToolDefinitionsTokens: Long,
        val compiledBodyBytes: Long,
        val wireBytes: Int,
        val alreadyReferencedCount: Int,
        val stuckArgCharsApprox: Int,
    )

    @Serializable
    data class MixedTrimMetrics(
        val trimCount: Int,
        val beforeTokens: Int,
        val afterTokens: Int,
        val beforeWireBytes: Int,
        val afterWireBytes: Int,
        val beforeWireDigest: String,
    )

    @Serializable
    data class StagedTrimMetrics(
        val initialTokens: Int,
        val initialWireBytes: Int,
        val directMaxTokens: Int,
        val directMaxWireBytes: Int,
        val directFoldedCount: Int,
        val afterSingleTrimTokens: Int,
        val afterSingleTrimSiblingUntouched: Boolean,
        val afterStagedMaxTokens: Int,
        val afterStagedMaxWireBytes: Int,
        val afterSecondMaxTokens: Int,
    )

    @Serializable
    data class AppendFoldMetrics(
        val controlMarkersRetained: Int,
        val treatmentMarkersRetained: Int,
        val controlTokens: Int,
        val treatmentTokens: Int,
        val controlWireBytes: Int,
        val treatmentWireBytes: Int,
        val controlOldPayloadInWire: Boolean,
        val treatmentOldPayloadInWire: Boolean,
    )

    @Serializable
    data class ReferenceScaleMetrics(
        val routineReadCount: Int,
        val fullReplayTokens: Int,
        val fullReplayWireBytes: Int,
        val outputOnlyTrimTokens: Int,
        val outputOnlyTrimRefTokens: Long,
        val outputOnlyTrimToolInputTokens: Long,
        val outputOnlyTrimWireBytes: Int,
        val perItemFoldTokens: Int,
        val perItemFoldRefTokens: Long,
        val perItemFoldToolInputTokens: Long,
        val perItemFoldWireBytes: Int,
    )

    @Serializable
    data class InvestigationHandoffMetrics(
        val withNotes: Boolean,
        val resumeProviderCalls: Int,
        val summaryCalls: Int,
        val toolDispatchesOnResume: Int,
        val firstResumedInputTokens: Int,
        val firstResumedWireBytes: Int,
        val privateThoughtLeaked: Boolean,
        val encryptedPayloadLeaked: Boolean,
        val disprovingEvidencePresent: Boolean,
        val workingSnapshotPresent: Boolean,
        val disprovedHypothesisInSnapshot: Boolean,
        val excludedCauseInSnapshot: Boolean,
    )

    @Serializable
    data class EndToEndParityMetrics(
        val turnProviderCalls: Int,
        val turnRetries: Int,
        val turnSummaryCalls: Int,
        val committedTrimmedCount: Int,
        val turnWireDigests: List<String>,
        val idlePreviewBefore: Int,
        val idlePreviewNet: Long,
        val singleTrimCommittedCount: Int,
        val compressionWireDigest: String,
        val compressionHasChatTools: Boolean,
    )

    /**
     * Replay a 24-step long loop under:
     * - `unmanaged_400k`: maintenance off, 400K hard limit (completes all 24 steps)
     * - `unmanaged_300k_hard_cap`: maintenance off, 300K hard limit (aborts on hard limit, never claims savings)
     * - `current_auto`: current production ContextManager.prepare with preference = 272K
     * - `simple_fixed_watermark`: test-only fixed-watermark comparator (trim eligible batches when > 272K)
     */
    private suspend fun runLongLoopComparison(
        workload: ContextBaselineWorkloads.LongLoopWorkload,
        research: (() -> ContextResearch?)? = null,
        autoOnly: Boolean = false,
    ): Pair<Map<String, ContextBaselineWorkloads.LongLoopMetrics>, Map<String, Pair<Long, Long>>> {
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val tools = ContextBaselineWorkloads.baselineTools()

        suspend fun replay(
            strategy: String,
            providerInputLimit: Int,
            enabled: Boolean,
            fixedWatermarkOnly: Boolean = false,
        ): Pair<ContextBaselineWorkloads.LongLoopMetrics, Pair<Long, Long>> {
            val model = ContextBaselineWorkloads.defaultModel(providerInputLimit = providerInputLimit)
            val params = TextGenerationParams(model, tools = tools, sessionId = "baseline-${workload.name}-$strategy")
            val compiler = ContextBaselineWorkloads.offlineCompiler(provider, model)

            var state = workload.initialState.copy(
                policy = workload.initialState.policy.copy(enabled = enabled),
            )
            // Bind initial pins before counting maintenance commits, just as for the v1 fixture.
            if (originals) state = originalWorkload(workload.initialMessages, state).state
            val baseMessages = workload.initialMessages.dropLast(1)
            var reply = workload.initialMessages.last()
            var observation: InputObservation? = null
            var lastPrefix: InputPrefix? = null
            val window = MainInputWindow()
            val scope = SampleScope(strategy, emptyList(), emptySet(), InputPreference(workload.preferenceTokens))
            var original: RequestBudget? = null

            var compileCount = 0
            var summaryCalls = 0
            var trimEvents = 0
            var totalTrimmedItems = 0
            var prefixRewrites = 0
            var calibrationLosses = 0
            var commitCount = 0
            var interruptedAt: Int? = null
            val trajectory = mutableListOf<Int>()

            val manager = ContextManager(provider, manualModel = model, manualParams = params, meter = AppRequestMeter) { _, _ ->
                summaryCalls++
                "Synthetic handoff summary #$summaryCalls covering prior completed work."
            }

            val runtime = Runtime.getRuntime()
            val memBefore = runtime.totalMemory() - runtime.freeMemory()
            val startNs = System.nanoTime()

            for ((idx, addition) in workload.stepAdditions.withIndex()) {
                val stepNum = idx + 1
                reply = reply.copy(
                    parts = reply.parts + addition,
                    committedPartCount = reply.parts.size + 1,
                    stepCount = (reply.stepCount ?: 0) + 1,
                )
                val messages = baseMessages + reply
                val history = if (originals) originalWorkload(messages, state) else ContextHistory(messages, state)

                lateinit var chosen: StepRequest
                val stepResult = runCatching {
                    if (!fixedWatermarkOnly) {
                        val prepared = manager.prepare(history, { throw it }, previous = observation,
                            outlook = window.outlook(scope, null, stepNum.toLong()), research = research?.invoke()) { projection ->
                            compileCount++
                            compiler.compile(projection, params, null).measure(provider, trackPrefix = true, meter = AppRequestMeter)
                        }
                        original = prepared.baseline
                        if (prepared.state != state) {
                            commitCount++
                            val addedTrims = prepared.state.trimmed.size - state.trimmed.size
                            if (addedTrims > 0) {
                                trimEvents++
                                totalTrimmedItems += addedTrims
                            }
                            state = prepared.state
                        }
                        chosen = prepared.request
                        prepared.budget
                    } else {
                        // Test-only simple fixed-watermark comparator using the same real protection & measurement boundary.
                        compileCount++
                        var compiled = compiler.compile(ContextProjection(history), params, null)
                            .measure(provider, trackPrefix = true, meter = AppRequestMeter)
                        var budget = compiled.budget.forChat(state.policy.strictInputTokens, observation)
                        if (budget.inputTokens > workload.preferenceTokens) {
                            val plan = history.planMaintenance(
                                MaintenanceOrigin.AUTOMATIC,
                                MaintenanceIntent.TRIM_ONLY,
                                provider,
                                model = model,
                                budget = budget,
                                params = params,
                                meter = AppRequestMeter,
                            )
                            if (plan.targets.isNotEmpty()) {
                                val nextHistory = plan.candidate
                                compileCount++
                                compiled = compiler.compile(ContextProjection(nextHistory), params, null)
                                    .measure(provider, trackPrefix = true, meter = AppRequestMeter)
                                budget = compiled.budget.forChat(state.policy.strictInputTokens, observation)
                                    .forRewriteOf(budget)
                                trimEvents++
                                totalTrimmedItems += plan.targets.size
                                commitCount++
                                state = nextHistory.state
                            }
                        }
                        chosen = compiled.step
                        budget.requireChatFits()
                        budget
                    }
                }

                if (stepResult.isFailure) {
                    val err = stepResult.exceptionOrNull()
                    assertTrue(
                        "Unexpected non-budget error in $strategy step $stepNum: $err",
                        err is ContextStateException && err.budgetExceeded,
                    )
                    interruptedAt = stepNum
                    break
                }

                val budget = stepResult.getOrThrow()
                val wire = capture(provider, chosen)
                assertEquals(strategy == "current_auto" && stepNum == 2, "[Tool results shortened." in wire)
                // Sliding is already above the preference before those reminders. Never
                // spend the space reclaimed by maintenance to insert a progress note.
                val refsDue = strategy == "current_auto" && workload.name == "long_loop_backlog" && stepNum % 6 == 0
                assertEquals(refsDue, "Recent refs (newest first;" in wire)
                val currentPrefix = budget.prefix
                // Keep the C01 simulated *report* frozen even though calibration now survives
                // a hint toggle. Neither this coarse proxy nor calibration is a real cache hit.
                val comparable = lastPrefix != null && currentPrefix != null && currentPrefix.extends(lastPrefix)
                val coarseHit = comparable && currentPrefix?.hintTokens == lastPrefix?.hintTokens
                if (lastPrefix != null && currentPrefix != null) {
                    if (!comparable) calibrationLosses++
                    if (!coarseHit) prefixRewrites++
                }
                val cached = if (coarseHit) {
                    (budget.inputTokens * 85) / 100
                } else 0
                val report = TokenUsage(promptTokens = budget.inputTokens, completionTokens = 128, cachedTokens = cached)
                observation = budget.observation(report)
                val now = stepNum.toLong()
                window.complete(scope, null, budget, window.compare(scope, original ?: budget, budget, null, now), report, true, now)
                lastPrefix = currentPrefix
                trajectory += budget.inputTokens
            }

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val memAfter = runtime.totalMemory() - runtime.freeMemory()
            val heapDeltaKb = ((memAfter - memBefore) / 1024L).coerceAtLeast(0L)

            if (strategy == "current_auto") assertEquals(trimEvents, calibrationLosses)
            return ContextBaselineWorkloads.LongLoopMetrics(
                strategy = strategy,
                stepsCompleted = trajectory.size,
                interruptedAtStep = interruptedAt,
                startTokens = trajectory.firstOrNull() ?: 0,
                endTokens = trajectory.lastOrNull() ?: 0,
                minTokens = trajectory.minOrNull() ?: 0,
                maxTokens = trajectory.maxOrNull() ?: 0,
                withinPreferenceSteps = trajectory.count { it <= workload.preferenceTokens },
                trimEvents = trimEvents,
                totalTrimmedItems = totalTrimmedItems,
                summaryCalls = summaryCalls,
                prefixRewrites = prefixRewrites,
                fullCompileCount = compileCount,
                commitCount = commitCount,
                trajectory = trajectory,
            ) to (elapsedMs to heapDeltaKb)
        }

        val results = linkedMapOf<String, ContextBaselineWorkloads.LongLoopMetrics>()
        val perf = linkedMapOf<String, Pair<Long, Long>>()
        for ((key, triple) in listOf(
            "unmanaged_400k" to Triple(400_000, false, false),
            "unmanaged_300k_hard_cap" to Triple(300_000, false, false),
            "current_auto" to Triple(400_000, true, false),
            "simple_fixed_watermark" to Triple(400_000, true, true),
        )) {
            if (autoOnly && key != "current_auto") continue
            val (metrics, timing) = replay(key, triple.first, triple.second, triple.third)
            results[key] = metrics
            perf[key] = timing
        }
        return results to perf
    }

    @Test fun `same C01 composite directly reconciles manual residuals with the next compiled request`() = runTest {
        val fixture = ContextBaselineWorkloads.mixedHistoryCompositeSession()
        val chat = fixture.conversation.originalWorkload()
        val target = LocalExecutionTarget(fixture.model, fixture.provider, false)
        val params = LocalTurnBinding(chat, target, DataAccess()).params(tools = ContextBaselineWorkloads.baselineTools())
        val compiler = ContextBaselineWorkloads.offlineCompiler(fixture.provider, fixture.model)
        val manager = ContextManager(fixture.provider, manualModel = fixture.model, manualParams = params,
            meter = AppRequestMeter) { _, _ -> error("local only") }
        suspend fun prepare(history: ContextHistory) = manager.prepare(history, { throw it }) { projection ->
            compiler.compile(projection, params, null).measure(fixture.provider, trackPrefix = true, meter = AppRequestMeter)
        }
        val before = prepare(ContextHistory(chat, DataAccess()))
        val options = MaintenanceOptions(MaintenanceIntent.TRIM_ONLY, MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
        val (plan, preview) = chat.manualPlan(target, options, MaintenanceOrigin.USER, meter = AppRequestMeter)
        preview.requireApproval(options, preview.version, false)
        assertEquals(3, preview.counts["PROTOCOL"])
        assertFalse("OUTSIDE_RANGE" in preview.counts)
        assertEquals(40, preview.rows.sumOf { it.folded })
        assertEquals(10, preview.rows.sumOf { it.references })
        assertFalse(preview.requiresModel)
        val local = manager.applyManual(plan, System.nanoTime())
        val reopened = chat.copy(contextState = Json.decodeFromString(Json.encodeToString(local.state)))
        val after = prepare(ContextHistory(reopened, DataAccess()))
        val residual = checkNotNull(preview.tools)
        val costs = checkNotNull(after.budget.costs)
        assertEquals(residual.arguments, costs.toolInput)
        assertEquals(residual.results, costs.toolOutput)
        assertEquals(residual.references, costs.references + costs.indexes)
        assertEquals(preview.estimatedNetTokens, (before.budget.localTokens - after.budget.localTokens).toLong())
        val policy = chat.contextState.policy.copy(enabled = true, allowHandoff = false, triggerTokens = 20_000)
        val auto = prepare(ContextHistory(chat.copy(contextState = chat.contextState.copy(policy = policy)), DataAccess()))
        assertEquals(0, local.state.records.single().summaryCalls)
        assertEquals(0, auto.record?.summaryCalls)
        val original = capture(fixture.provider, before.request)
        assertTrue("inline-script-body" in original)
        for (result in listOf(after, auto)) {
            val wire = capture(fixture.provider, result.request)
            assertTrue(wire.length < original.length && "inline-script-body" !in wire)
            assertTrue("All 40 scripts finished." in wire && "Now trace" in wire)
        }
        println("C10 composite history=${preview.before}->${plan.afterTrim} request=${before.budget.localTokens}->${after.budget.localTokens} auto=${auto.budget.localTokens} $residual")
    }

    private suspend fun runCompositeSessionBaseline(): CompositeMetrics {
        val sample = ContextBaselineWorkloads.mixedHistoryCompositeSession()
        val fixture = sample.copy(conversation = sample.conversation.sample())
        val target = LocalExecutionTarget(fixture.model, fixture.provider, stream = false)
        val options = MaintenanceOptions(
            intent = MaintenanceIntent.TRIM_ONLY,
            scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX,
        )
        val (plan, preview) = fixture.conversation.manualPlan(
            target = target,
            options = options,
            origin = MaintenanceOrigin.USER,
            access = DataAccess(),
            meter = AppRequestMeter,
        )
        assertFalse(preview.requiresModel)

        val params = LocalTurnBinding(fixture.conversation, target, DataAccess())
            .params(tools = ContextBaselineWorkloads.baselineTools())
        val compiler = ContextBaselineWorkloads.offlineCompiler(fixture.provider, fixture.model)
        val history = ContextHistory(fixture.conversation, DataAccess())
        val compiled = compiler.compile(ContextProjection(history), params, null)
            .measure(fixture.provider, trackPrefix = true, meter = AppRequestMeter)
        val costs = checkNotNull(compiled.budget.costs)
        val wire = capture(fixture.provider, compiled.step)

        // Idle preview counts history only; compiled chat request includes system prompt + tool schemas + framing.
        assertTrue(compiled.budget.inputTokens > preview.before)
        // Stuck arguments in the 40 already-referenced calls contribute significant toolInput cost.
        assertTrue(costs.toolInput > 10_000L)
        assertTrue(costs.references > 0L)

        return CompositeMetrics(
            idlePreviewBeforeTokens = preview.before,
            idlePreviewEstimatedNetTokens = preview.estimatedNetTokens,
            idlePreviewRemainingTokens = preview.before - preview.estimatedNetTokens,
            idlePreviewTargetCount = plan.targets.size,
            idlePreviewRequiresModel = preview.requiresModel,
            idleDecisionCounts = preview.counts.toSortedMap(),
            compiledInputTokens = compiled.budget.inputTokens,
            // Frozen C01 included the protocol envelope in the native call total.
            compiledToolInputTokens = costs.toolInput + costs.toolEnvelope,
            compiledToolOutputTokens = costs.toolOutput,
            compiledReferenceTokens = costs.references,
            compiledBodyTokens = costs.body,
            compiledPromptsAndMemoryTokens = costs.promptsAndMemory,
            compiledToolDefinitionsTokens = costs.toolDefinitions,
            compiledBodyBytes = compiled.budget.bodyBytes,
            wireBytes = wire.toByteArray().size,
            alreadyReferencedCount = fixture.alreadyReferencedCount,
            stuckArgCharsApprox = fixture.stuckArgCharsApprox,
        )
    }

    private suspend fun runC031MixedServerAndThoughtBaseline(): Map<String, MixedTrimMetrics> {
        val provider = ContextBaselineWorkloads.defaultChatProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
            sessionId = ContextBaselineWorkloads.fixedUuid(400).toString())
        val options = MaintenanceOptions(
            intent = MaintenanceIntent.TRIM_ONLY,
            scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX,
        )

        val cases = linkedMapOf(
            "pure_local" to ContextBaselineWorkloads.c031MixedServerAndThought(null, false),
            "server_after_4" to ContextBaselineWorkloads.c031MixedServerAndThought(4, false),
            "server_at_start" to ContextBaselineWorkloads.c031MixedServerAndThought(0, false),
            "server_after_4_with_unreplayed_thought" to ContextBaselineWorkloads.c031MixedServerAndThought(4, true),
        )
        val out = linkedMapOf<String, MixedTrimMetrics>()
        for ((name, sample) in cases) {
            val history = sample.sample()
            val beforeStep = StepRequest(ContextProjection(history).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val beforeWire = capture(provider, beforeStep.step)
            val plan = history.planMaintenance(
                MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider,
                model = model, options = options, params = params, meter = AppRequestMeter,
            )
            val afterStep = StepRequest(ContextProjection(plan.candidate).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val afterWire = capture(provider, afterStep.step)
            if (originals) {
                assertFalse("shell-log-" in afterWire || "internal scratch thought" in afterWire)
                assertTrue("shell-latest" in afterWire)
                assertEquals(name != "pure_local", "srv-doc" in afterWire)
                assertEquals(10, Regex("ref=t:").findAll(afterWire).count())
                assertTrue(plan.targets.all { it.toolName == "workspace_shell" && !it.foldCall })
                assertFalse(plan.requiresModel)
            }
            out[name] = MixedTrimMetrics(
                trimCount = plan.targets.size,
                beforeTokens = beforeStep.budget.inputTokens,
                afterTokens = afterStep.budget.inputTokens,
                beforeWireBytes = beforeWire.toByteArray().size,
                afterWireBytes = afterWire.toByteArray().size,
                beforeWireDigest = fingerprint(beforeWire).take(16),
            )
        }
        // The aggregated legacy fixture cannot prove the response boundaries. The
        // immutable workload can: every independent local result, never the server item.
        if (originals) for (item in out.values) {
            assertEquals(10, item.trimCount)
            assertTrue(item.afterTokens < item.beforeTokens - 5000)
            assertTrue(item.afterWireBytes < item.beforeWireBytes - 20000)
        }
        // A thought omitted on this target changes neither the baseline nor the opportunity.
        assertEquals(
            out.getValue("server_after_4").beforeWireDigest,
            out.getValue("server_after_4_with_unreplayed_thought").beforeWireDigest,
        )
        return out
    }

    private suspend fun runC031StagedParallelTrimBaseline(): StagedTrimMetrics {
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
            sessionId = ContextBaselineWorkloads.fixedUuid(410).toString())
        val base = ContextBaselineWorkloads.c031ParallelLargeScriptPair().sample()
        val reply = base.branch[1]
        val maxTrim = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)

        suspend fun measureHistory(h: ContextHistory): Pair<Int, Int> {
            val step = StepRequest(ContextProjection(h).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val wire = capture(provider, step.step)
            return step.budget.inputTokens to wire.toByteArray().size
        }

        val (initTokens, initWire) = measureHistory(base)

        // Path A: Direct ALL + TRIM_ONLY + MAX folds whole group (inputs + outputs).
        val directPlan = base.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider, model = model, options = maxTrim, params = params, meter = AppRequestMeter)
        val (directTokens, directWire) = measureHistory(directPlan.candidate)
        val directFoldedCount = directPlan.candidate.state.trimmed.count { it.foldCall }
        assertEquals(2, directFoldedCount)

        // Path B: First single-item TRIM on part 0 (must not touch sibling part 1).
        val status = checkNotNull(base.statusFor(reply.id))
        val afterSingle = base.applyCommand(
            ContextCommand(reply.id, status.version, ContextAction.TRIM, index = 0),
            provider, params, meter = AppRequestMeter,
        )
        val (singleTokens, _) = measureHistory(afterSingle)
        val siblingUntouched = afterSingle.state.trimmed.map { it.partIndex } == listOf(0)
        assertTrue(siblingUntouched)
        assertFalse(afterSingle.state.trimmed.single().foldCall)

        // After a single result reference the whole group is now in scope.
        val stagedPlan = afterSingle.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider, model = model, options = maxTrim, params = params, meter = AppRequestMeter)
        val (stagedTokens, stagedWire) = measureHistory(stagedPlan.candidate)

        // No second credit for an already folded group.
        val secondPlan = stagedPlan.candidate.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider, model = model, options = maxTrim, params = params, meter = AppRequestMeter)
        val (secondTokens, _) = measureHistory(secondPlan.candidate)

        assertEquals(directTokens, stagedTokens)
        assertEquals(directWire, stagedWire)
        assertEquals(directPlan.candidate.state.trimmed, stagedPlan.candidate.state.trimmed)
        assertEquals(2, stagedPlan.targets.size)
        assertEquals(0, secondPlan.targets.size)
        assertEquals(0L, secondPlan.estimatedNetTokens)
        assertEquals((singleTokens - stagedTokens).toLong(), stagedPlan.estimatedNetTokens)
        assertEquals(stagedTokens, secondTokens)

        return StagedTrimMetrics(
            initialTokens = initTokens,
            initialWireBytes = initWire,
            directMaxTokens = directTokens,
            directMaxWireBytes = directWire,
            directFoldedCount = directFoldedCount,
            afterSingleTrimTokens = singleTokens,
            afterSingleTrimSiblingUntouched = siblingUntouched,
            afterStagedMaxTokens = stagedTokens,
            afterStagedMaxWireBytes = stagedWire,
            afterSecondMaxTokens = secondTokens,
        )
    }

    @Test
    fun `append replay eligibility comes only from the recorded source`() = runTest {
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
            sessionId = ContextBaselineWorkloads.fixedUuid(420).toString())
        val sample = ContextBaselineWorkloads.c031AppendAfterFoldedBatches(true)
        val (question, row) = sample.original
        for (origin in listOf(null, provider, provider.copy(apiKey = "foreign"))) {
            val source = origin?.executionSource(model)
            val segments = listOfNotNull(source?.let { ExecutionSegment(0, row.parts.size, it, userAnchor = question.id) })
            val original = sample.copy(original = listOf(question, row.copy(executionSegments = segments)))
            val converted = originalWorkload(original.original, original.state)
            val pairs = listOf(original, converted).map { history ->
                val step = StepRequest(ContextProjection(history).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
                val wire = ContextBaselineWorkloads.captureWireBody(provider, step.step)
                assertEquals(origin == provider, "web_search_call" in wire)
                assertEquals(origin == provider, "late query" in wire)
                assertTrue("late snippet" in wire && "keep-3-out" in wire)
                if (history === converted) {
                    assertTrue("fold-1-out" !in wire && "fold-2-out" !in wire && "fold-1-in" !in wire && "fold-2-in" !in wire)
                    assertEquals(2, Regex("ref=t:").findAll(wire).count())
                }
                step.budget.inputTokens to wire
            }
            val (oldCost, oldBody) = pairs.first()
            val (newCost, newBody) = pairs.last()
            assertTrue(newCost < oldCost - 6000 && newBody.length < oldBody.length - 24000)
            if (origin != provider) {
                val search = converted.branch.single { it.parts.any { part -> part is UIMessagePart.ServerTool } }
                assertTrue("history://message/${search.id}/part/0" in newBody)
            }
        }
    }

    private suspend fun runC031AppendAfterFoldedBaseline(): AppendFoldMetrics {
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
            sessionId = ContextBaselineWorkloads.fixedUuid(420).toString())

        val control = ContextBaselineWorkloads.c031AppendAfterFoldedBatches(appendServerSearch = false).sample()
        val treatment = ContextBaselineWorkloads.c031AppendAfterFoldedBatches(appendServerSearch = true).sample()

        val controlStep = StepRequest(ContextProjection(control).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
        val events = mutableListOf<ResearchEvent>()
        val observer = ContextResearch({ true }, { events += it }, { error("lost observation") })
        val treatmentStep = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("not authorized") }
            .prepare(treatment.copy(), { throw it }, research = observer) {
                StepRequest(it.render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            }
        val fallback = events.filterIsInstance<ResearchEvent.Fallback>()
        assertEquals(if (originals) 0 else 2, fallback.size)
        assertEquals(treatmentStep.baseline.localTokens, treatmentStep.budget.localTokens)
        assertNull(treatmentStep.record)
        val controlWire = capture(provider, controlStep.step)
        val treatmentWire = capture(provider, treatmentStep.request)

        val controlHasOld = "fold-1-out" in controlWire || "fold-2-out" in controlWire
        val treatmentHasOld = "fold-1-out" in treatmentWire || "fold-2-out" in treatmentWire
        // The immutable responses prove the appended search is unrelated.
        assertEquals(2, control.state.trimmed.size)
        assertEquals(2, treatment.state.trimmed.size)
        assertFalse(controlHasOld)
        assertFalse("web_search_call" in treatmentWire || "late query" in treatmentWire)
        if (originals) {
            assertFalse(treatmentHasOld)
            assertTrue(treatmentStep.budget.inputTokens - controlStep.budget.inputTokens in 1..100)
            assertTrue(treatmentWire.length - controlWire.length in 1..500)
            assertTrue("late snippet" in treatmentWire && "append-4" in treatmentWire)
        }

        return AppendFoldMetrics(
            controlMarkersRetained = control.state.trimmed.size,
            treatmentMarkersRetained = treatment.state.trimmed.size,
            controlTokens = controlStep.budget.inputTokens,
            treatmentTokens = treatmentStep.budget.inputTokens,
            controlWireBytes = controlWire.toByteArray().size,
            treatmentWireBytes = treatmentWire.toByteArray().size,
            controlOldPayloadInWire = controlHasOld,
            treatmentOldPayloadInWire = treatmentHasOld,
        )
    }

    private suspend fun runPerItemReferenceScalingBaseline(): List<ReferenceScaleMetrics> {
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel(providerInputLimit = 500_000)
        val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
            sessionId = ContextBaselineWorkloads.fixedUuid(500).toString())

        return listOf(10, 50, 200).map { count ->
            val base = ContextBaselineWorkloads.designDiscussionWithRoutineReads(count).sample()

            // 1. Full replay
            val fullStep = StepRequest(ContextProjection(base).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val fullWire = capture(provider, fullStep.step)

            // 2. Output-only trim on routine reads (keep call inputs, replace each output with per-item ref)
            val outputOnlyRefs = (0 until count).mapTo(mutableSetOf()) { idx ->
                val reply = base.branch[if (originals) idx + 1 else 1]
                val block = if (originals) 0 else idx
                val call = reply.parts[block] as UIMessagePart.Tool
                TrimmedOutput(reply.id, call.toolCallId, block, 1024L, reply.blockVersion(block), manual = true, foldCall = false)
            }
            val outputOnly = base.copy(state = base.state.copy(trimmed = outputOnlyRefs))
            val outStep = StepRequest(ContextProjection(outputOnly).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val outWire = capture(provider, outStep.step)
            val outCosts = checkNotNull(outStep.budget.costs)

            // 3. Per-item folded short records (foldCall = true on each routine read)
            val foldedRefs = outputOnlyRefs.mapTo(mutableSetOf()) { it.copy(foldCall = true) }
            val folded = base.copy(state = base.state.copy(trimmed = foldedRefs))
            val foldStep = StepRequest(ContextProjection(folded).render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            val foldWire = capture(provider, foldStep.step)
            val foldCosts = checkNotNull(foldStep.budget.costs)

            // Necessary facts (write, failed test, ask_user decision) and prose stay intact in all representations.
            for (wire in listOf(fullWire, outWire, foldWire)) {
                assertTrue("workspace_write_file" in wire)
                assertTrue("FAILED: RequestMeterTest" in wire)
                assertTrue("Yes, idle preview must never run OCR or uploads." in wire)
                assertTrue("Design rationale:" in wire)
            }

            ReferenceScaleMetrics(
                routineReadCount = count,
                fullReplayTokens = fullStep.budget.inputTokens,
                fullReplayWireBytes = fullWire.toByteArray().size,
                outputOnlyTrimTokens = outStep.budget.inputTokens,
                outputOnlyTrimRefTokens = outCosts.references,
                outputOnlyTrimToolInputTokens = outCosts.toolInput + outCosts.toolEnvelope,
                outputOnlyTrimWireBytes = outWire.toByteArray().size,
                perItemFoldTokens = foldStep.budget.inputTokens,
                perItemFoldRefTokens = foldCosts.references,
                perItemFoldToolInputTokens = foldCosts.toolInput + foldCosts.toolEnvelope,
                perItemFoldWireBytes = foldWire.toByteArray().size,
            )
        }.also { rows ->
            // Confirm linear growth of per-item reference tokens across 10 -> 50 -> 200.
            assertTrue(rows[1].perItemFoldRefTokens > rows[0].perItemFoldRefTokens * 3)
            assertTrue(rows[2].perItemFoldRefTokens > rows[1].perItemFoldRefTokens * 3)
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runInvestigationHandoffBaseline(): Map<String, InvestigationHandoffMetrics> {
        val engine = TurnEngine()
        val results = linkedMapOf<String, InvestigationHandoffMetrics>()
        for (withNotes in listOf(true, false)) {
            val sample = ContextBaselineWorkloads.readOnlyInvestigationInterruptedFixture(withWorkingNotes = withNotes)
            val fixture = sample.copy(conversation = sample.conversation.sample())
            val store = FakeConversationStore(fixture.conversation)
            val session = ConversationSession(fixture.conversation.id, fixture.conversation, backgroundScope, store, {})
            session.initialize(load = { fixture.conversation })

            var providerCalls = 0
            var summaryCalls = 0
            var toolDispatches = 0
            lateinit var firstResumedStep: StepRequest
            var firstResumedBudget: RequestBudget? = null

            val tools = ContextBaselineWorkloads.baselineTools().map { tool ->
                tool.copy(execute = {
                    toolDispatches++
                    listOf(UIMessagePart.Text("unexpected tool re-dispatch"))
                })
            }
            val providerBImpl = object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting) = listOf(fixture.modelB)
                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("stream expected")

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> = flow {
                    providerCalls++
                    if (providerCalls == 1) firstResumedStep = StepRequest(messages, params)
                    emit(StreamChunk.TextStart("t1"))
                    emit(StreamChunk.TextDelta("t1", "Root cause confirmed: unstable buildTimestamp in generated manifest."))
                    emit(StreamChunk.Finish("end_turn"))
                }
            }

            val interrupted = fixture.conversation.currentMessages.last()
            val outcome = engine.runBaseline(session, "resume-$withNotes", breakpoint = interrupted, originals = originals) { chat ->
                val scope = LocalTurnScope(fixture.settings.localResources(chat), chat)
                val compiler = ContextBaselineWorkloads.offlineCompiler(fixture.providerB, fixture.modelB)
                val turn = ChatTurnContext(fixture.settings.retryPolicy(), chat, compiler, scope, { true }, tools, meter = AppRequestMeter)
                val params = TextGenerationParams(fixture.modelB, tools = tools, sessionId = chat.id.toString())
                val maintenance = SessionContext(session.contextPort(), turn, { _, _, _, _ ->
                    summaryCalls++
                    "unexpected summary"
                }, "compressing")
                PreparedTurn(
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        AgentRequest(providerBImpl, fixture.providerB, history, tools, stream = true) to object : AgentHooks {
                            override suspend fun prepareStep(input: StepInput, rejected: StepRequest?): StepRequest =
                                prepareStep(input.history)

                            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest =
                                maintenance.prepare(messages, null) { projection ->
                                    compiler.compile(projection, params, null)
                                        .measure(fixture.providerB, trackPrefix = true, meter = AppRequestMeter)
                                        .also { if (firstResumedBudget == null) firstResumedBudget = it.budget }
                                }
                        }
                    },
                    resumeTarget = turn.resumeTarget(tools),
                    onDurableStep = maintenance::onDurableStep,
                )
            }
            assertEquals(TurnOutcome.Completed, outcome)
            assertEquals(1, providerCalls)
            assertEquals(0, summaryCalls)
            assertEquals(0, toolDispatches)
            val saved = checkNotNull(store.persisted)
            assertEquals(interrupted.id, saved.currentMessages.last().id)
            assertTrue("Root cause confirmed" in saved.currentMessages.last().toText())
            if (originals) {
                val before = fixture.conversation.messageNodes.last().selectedCandidate!!.originals
                val after = saved.messageNodes.last().selectedCandidate!!.originals
                assertEquals(before, after.take(before.size))
                assertEquals(1, after.drop(before.size).count { it is ModelResponse })
                assertTrue(after.drop(before.size).none { it is CallDispatch || it is LocalResult })
            }

            val wire = capture(fixture.providerB, firstResumedStep)
            val privateLeaked = fixture.privateThoughtText in wire
            val encryptedLeaked = fixture.privateEncryptedPayload in wire
            val evidencePresent = fixture.disprovingEvidence in wire
            val snapshotPresent = "Committed session working memory" in wire
            val hypothesisInSnapshot = fixture.disprovedHypothesis in wire
            val excludedInSnapshot = fixture.excludedCause in wire

            assertFalse(privateLeaked)
            assertFalse(encryptedLeaked)
            assertTrue(evidencePresent)
            assertEquals(withNotes, snapshotPresent)
            assertEquals(withNotes, hypothesisInSnapshot)
            assertEquals(withNotes, excludedInSnapshot)

            val key = if (withNotes) "with_working_notes" else "without_working_notes"
            results[key] = InvestigationHandoffMetrics(
                withNotes = withNotes,
                resumeProviderCalls = providerCalls,
                summaryCalls = summaryCalls,
                toolDispatchesOnResume = toolDispatches,
                firstResumedInputTokens = checkNotNull(firstResumedBudget).inputTokens,
                firstResumedWireBytes = wire.toByteArray().size,
                privateThoughtLeaked = privateLeaked,
                encryptedPayloadLeaked = encryptedLeaked,
                disprovingEvidencePresent = evidencePresent,
                workingSnapshotPresent = snapshotPresent,
                disprovedHypothesisInSnapshot = hypothesisInSnapshot,
                excludedCauseInSnapshot = excludedInSnapshot,
            )
        }
        return results
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runEndToEndTurnParityBaseline(
        journal: ContextJournal? = null,
        chatId: Uuid = ContextBaselineWorkloads.fixedUuid(9320),
        betweenSteps: suspend () -> Unit = {},
        observe: (Conversation) -> Unit = {},
    ): EndToEndParityMetrics {
        val model = ContextBaselineWorkloads.defaultModel(idSeed = 9020, modelId = "parity-model", providerInputLimit = 128_000)
        val providerSetting = ContextBaselineWorkloads.defaultResponsesProvider(idSeed = 9120, apiKey = "parity-key")
            .copy(models = listOf(model))
        val assistant = Assistant(id = ContextBaselineWorkloads.fixedUuid(9220), name = "Parity", chatModelId = model.id, streamOutput = false)
        val settings = Settings(
            assistantId = assistant.id,
            chatModelId = model.id,
            assistants = listOf(assistant),
            providers = listOf(providerSetting),
        )
        val q1 = ContextBaselineWorkloads.userMessage(700, "Inspect older module logs and then verify module 3.")
        val oldCall = ContextBaselineWorkloads.shellCall("old-1", 1, "cat old1.log", ContextBaselineWorkloads.asciiBlock("old1", 1_500))
        val oldCall2 = ContextBaselineWorkloads.shellCall("old-2", 2, "cat old2.log", ContextBaselineWorkloads.asciiBlock("old2", 1_500))
        val a1 = ContextBaselineWorkloads.assistantMessage(701, listOf(oldCall, oldCall2, UIMessagePart.Text("Checked old logs.")), stepCount = 2)
        val q2 = ContextBaselineWorkloads.userMessage(702, "Now read module 3 and finish.")
        val initial = Conversation(
            id = chatId,
            assistantId = assistant.id,
            messageNodes = listOf(q1, a1, q2).map { it.toMessageNode() },
            contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = true, triggerTokens = 50_000, keepRecentAgentSteps = 1),
            ),
        ).bindConfig(settings).sample()

        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })

        var toolDispatches = 0
        val tools = listOf(
            me.rerere.ai.core.Tool("inspect_mod", "Inspect a module", isReadOnly = true) {
                toolDispatches++
                betweenSteps()
                listOf(UIMessagePart.Text(ContextBaselineWorkloads.asciiBlock("mod3-result", 600)))
            },
        )
        var providerCalls = 0
        var retries = 0
        var summaryCalls = 0
        val wireDigests = mutableListOf<String>()

        val fakeProvider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = error("non-streaming expected")

            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                providerCalls++
                val wire = capture(providerSetting, StepRequest(messages, params))
                wireDigests += fingerprint(wire).take(16)
                return when (providerCalls) {
                    1 -> TextGenerationResult(
                        id = "parity-resp-1",
                        model = model.modelId,
                        message = UIMessage(
                            id = ContextBaselineWorkloads.fixedUuid(790),
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Tool("m3", "inspect_mod", "{}")),
                            createdAt = ContextBaselineWorkloads.fixedTime,
                        ),
                        usage = TokenUsage(3_500, 32),
                        finishReason = "tool_calls",
                    )
                    // Simulate provider input rejection on step 2 before any output -> triggers 1 recovery retry!
                    2 -> {
                        retries++
                        throw HttpException("context_length_exceeded: input too long", code = "context_length_exceeded")
                    }
                    3 -> TextGenerationResult(
                        id = "parity-resp-3",
                        model = model.modelId,
                        message = UIMessage(
                            id = ContextBaselineWorkloads.fixedUuid(791),
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Text("Module 3 verified after recovery.")),
                            createdAt = ContextBaselineWorkloads.fixedTime,
                        ),
                        usage = TokenUsage(1_200, 24),
                        finishReason = "stop",
                    )
                    else -> error("unexpected call #$providerCalls")
                }
            }
        }

        val engine = TurnEngine()
        val ledger = FakeUsageRecordDAO()
        val recorder = usageStorage(ledger, this)
        lateinit var prices: AttemptPrices
        val outcome = engine.runBaseline(session, "parity-turn", originals = originals) { chat ->
            val scope = LocalTurnScope(settings.localResources(chat), chat)
            val compiler = ContextBaselineWorkloads.offlineCompiler(providerSetting, model)
            val turn = ChatTurnContext(settings.retryPolicy(), chat, compiler, scope, { true }, tools, meter = AppRequestMeter)
            val params = TextGenerationParams(model, tools = tools, sessionId = chat.id.toString())
            prices = turn.chatPrices
            val recorded = recorder.wrap(fakeProvider, UsageTag(UsageSource.CHAT, conversationId = chat.id), prices, scope::research)
            val maintenance = SessionContext(session.contextPort(), turn, { _, _, _, _ ->
                summaryCalls++
                "unexpected summary"
            }, "compressing", journal = journal?.let { it::open })
            PreparedTurn(
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                    AgentRequest(recorded, providerSetting, history, tools, stream = false,
                        checkBinding = { maintenance.validateBudget() }) to object : AgentHooks {
                        override suspend fun prepareStep(input: StepInput, rejected: StepRequest?): StepRequest {
                            val compile = compiler.preparation(providerSetting, params, null, turn.meter)
                            return maintenance.prepare(input.history, rejected) { compile(it.forStep(input)) }
                        }

                        override suspend fun prepareStep(messages: List<UIMessage>) =
                            maintenance.prepare(messages, null, compiler.preparation(providerSetting, params, null, turn.meter))

                        override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest) =
                            maintenance.prepare(messages, rejected, compiler.preparation(providerSetting, params, null, turn.meter))
                    }
                },
                resumeTarget = turn.resumeTarget(tools),
                onDurableStep = maintenance::onDurableStep,
            )
        }
        assertEquals(TurnOutcome.Completed, outcome)
        assertEquals(3, providerCalls)
        assertEquals(1, retries)
        assertEquals(1, toolDispatches)
        assertEquals(0, summaryCalls)

        testScheduler.runCurrent()
        assertEquals(3, prices.totals.attempts)
        assertEquals(1, prices.totals.missing)
        assertEquals(listOf(3500, 1200), ledger.records.map { it.promptTokens })
        val samples = session.mainInputs.samples
        assertEquals(listOf(3500, 1200), samples.map { it.measured })
        assertEquals(2, session.mainInputs.feedback!!.hits)
        assertNull(session.mainInputs.feedback!!.measuredPercent)
        assertTrue(samples.last().change.savedTokens > 0)
        assertTrue(samples.last().change.savedBytes > 0)
        assertNull(samples.last().change.selected.inputCost)
        val committed = checkNotNull(store.persisted)
        observe(committed)
        // Same value and size: the later log preserves more of the ordered prefix on retry.
        assertEquals("old-2", committed.contextState.trimmed.single().toolCallId)
        if (originals) {
            val facts = committed.messageNodes.last().selectedCandidate!!.originals
            assertEquals(3, facts.count { it is ModelAttempt })
            assertEquals(2, facts.count { it is ModelResponse })
            assertEquals(1, facts.count { it is LocalResult })
            assertEquals(1, facts.count { it is CallDispatch })
            val attempts = facts.filterIsInstance<ModelAttempt>()
            assertEquals(attempts[1].id, facts.filterIsInstance<AttemptFailure>().single().attemptId)
            assertEquals(attempts[1].stepId, attempts[2].stepId)
            assertEquals(attempts.map { it.stepId }.distinct(), samples.map { it.stepId })
            assertEquals(listOf(attempts[0].usageRecordId, attempts[2].usageRecordId), ledger.records.map { it.id })
            assertEquals(listOf(attempts[0].id, attempts[2].id), facts.filterIsInstance<ModelResponse>().map { it.attemptId })
            assertEquals(listOf(3500, 1200), facts.filterIsInstance<ModelResponse>().map { it.usage?.reportedInput })
            assertEquals(LocalResult.Outcome.SUCCESS, facts.filterIsInstance<LocalResult>().single().outcome)
        }

        // Idle preview + ContextCommands + toolless compression wire check on the committed state
        val target = checkNotNull(settings.localTarget(committed))
        val (_, idlePreview) = committed.manualPlan(
            target,
            MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX),
            MaintenanceOrigin.USER,
            access = DataAccess(),
            meter = AppRequestMeter,
        )

        // Single-message ContextAction.TRIM on fresh un-trimmed copy of the committed conversation
        val untrimmed = committed.copy(contextState = committed.contextState.copy(trimmed = emptySet()))
        val hUntrimmed = ContextHistory(untrimmed)
        val statusA1 = checkNotNull(hUntrimmed.statusFor(hUntrimmed.branch[1].id))
        val singleTrimmed = hUntrimmed.applyCommand(
            ContextCommand(statusA1.messageId, statusA1.version, ContextAction.TRIM, index = 0),
            providerSetting,
            LocalTurnBinding(untrimmed, target, DataAccess()).params(),
            meter = AppRequestMeter,
        )
        assertEquals(1, singleTrimmed.state.trimmed.size)

        // Toolless compression dispatch wire verification
        val compressionBodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            compressionBodies += Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            val body = """{"id":"resp_cmp","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"handoff summary"}]}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("no account") }
        val compTurn = settings.compressionInputs(committed).compressionContext(committed, meter = AppRequestMeter) {
            settings.liveTurn(committed, checkNotNull(committed.config), compression = true)
        }
        compTurn.dispatchCompression(hUntrimmed.branch.takeWhile { it.id != q2.id }, "Summarize prior module log inspection.") {
            recorder.wrap(manager.getProviderByType(compTurn.providerSetting), UsageTag(UsageSource.COMPRESSION), compTurn.summaryPrices)
        }
        assertEquals(1, compTurn.summaryPrices.totals.attempts)
        assertEquals(samples, session.mainInputs.samples)
        val compWire = compressionBodies.single().also { outboundDigests += fingerprint(it) }
        val hasChatTools = "\"inspect_mod\"" in compWire || "\"tools\"" in compWire
        assertFalse(hasChatTools)

        return EndToEndParityMetrics(
            turnProviderCalls = providerCalls,
            turnRetries = retries,
            turnSummaryCalls = summaryCalls,
            committedTrimmedCount = committed.contextState.trimmed.size,
            turnWireDigests = wireDigests,
            idlePreviewBefore = idlePreview.before,
            idlePreviewNet = idlePreview.estimatedNetTokens,
            singleTrimCommittedCount = singleTrimmed.state.trimmed.size,
            compressionWireDigest = fingerprint(compWire).take(16),
            compressionHasChatTools = hasChatTools,
        )
    }

    @Test
    fun `two unobserved turns can share a writer while one waits for its tool`() = runTest {
        originals = true
        val root = Files.createTempDirectory("context-overlap").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val journal = ContextJournal(backgroundScope, dispatcher) { root }
            journal.setEnabled(true)
            val chats = mutableListOf<Conversation>()
            runEndToEndTurnParityBaseline(journal, Uuid.random(), betweenSteps = {
                runEndToEndTurnParityBaseline(journal, Uuid.random()) { chats += it }
            }) { chats += it }
            testScheduler.runCurrent()
            assertEquals(2, chats.size)
            val reopened = ContextJournal(backgroundScope, dispatcher) { root }
            for (chat in chats) {
                val answer = chat.messageNodes.last().selectedCandidate!!
                val step = answer.originals.filterIsInstance<ModelAttempt>().last().stepId
                val page = reopened.read(chat.id, step, null, 20) { it.event is ResearchEvent.Attempt }
                assertEquals(4, page.rows.size)
                assertTrue(page.rows.all { it.link.candidateId == answer.id && it.link.stepId == step })
                assertEquals(2, page.rows.map { it.link.preparationId }.distinct().size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `research on off and disk failure preserve the same long loop and rejected step`() = runTest {
        originals = true
        val root = Files.createTempDirectory("context-research").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val loopId = Uuid.random()
            val candidate = Uuid.random()
            val run = Uuid.random()
            val normal = ContextJournal(backgroundScope, dispatcher) { root }
            var diskAvailable = false
            val broken = ContextJournal(backgroundScope, dispatcher) {
                check(diskAvailable) { "simulated private disk failure" }
                root.resolve("recovered")
            }
            val times = mutableListOf<Long>()
            lateinit var committed: Conversation
            suspend fun replay(journal: ContextJournal): Triple<ContextBaselineWorkloads.LongLoopMetrics, EndToEndParityMetrics, List<String>> {
                outboundDigests.clear()
                val start = System.nanoTime()
                val loop = runLongLoopComparison(ContextBaselineWorkloads.longLoopSlidingOneBatchPerStep(),
                    research = { journal.open(ResearchLink(loopId, candidate, run, Uuid.random(), Uuid.random())) }, autoOnly = true)
                val parity = runEndToEndTurnParityBaseline(journal) { committed = it }
                testScheduler.runCurrent()
                times += elapsed(start)
                return Triple(loop.first.getValue("current_auto"), parity, outboundDigests.toList())
            }
            // Warm up the compiler and mock HTTP stack before comparing wall times.
            replay(normal)
            times.clear()
            val off = replay(normal)
            assertTrue(root.listFiles()!!.isEmpty())
            assertEquals(24, off.first.stepsCompleted)
            normal.setEnabled(true)
            assertEquals(off, replay(normal))
            normal.setEnabled(false)
            val answer = checkNotNull(committed.messageNodes.last().selectedCandidate)
            val attempts = answer.originals.filterIsInstance<ModelAttempt>()
            val reopened = ContextJournal(backgroundScope, dispatcher) { root }
            val rows = mutableListOf<ResearchRow>()
            var cursor: String? = null
            do {
                val page = reopened.read(committed.id, null, cursor, 3) { true }
                assertFalse(page.incomplete)
                rows += page.rows
                cursor = page.next
            } while (cursor != null)
            assertTrue(rows.all { it.link.candidateId == answer.id })
            assertEquals(2, rows.map { it.link.stepId }.distinct().size)
            assertEquals(3, rows.map { it.link.preparationId }.distinct().size)
            val events = rows.asReversed().map { it.event }
            val calls = events.filterIsInstance<ResearchEvent.Attempt>()
            assertEquals(attempts.map { it.id }, calls.filter { it.stage == ResearchStage.DISPATCH }.map { it.attemptId })
            assertEquals(attempts[1].id, calls.single { it.stage == ResearchStage.REJECTED }.attemptId)
            assertNull(calls.single { it.stage == ResearchStage.REJECTED }.input)
            assertEquals(listOf(3500, 1200), events.filterIsInstance<ResearchEvent.Sample>().map { it.reported })
            assertEquals(1, events.filterIsInstance<ResearchEvent.Prepare>().count { it.recovery })
            assertTrue(events.filterIsInstance<ResearchEvent.Changes>().flatMap { it.items }.any { change ->
                committed.contextState.trimmed.any { it.messageId == change.originalId && it.partIndex == change.index }
            })
            assertTrue(events.filterIsInstance<ResearchEvent.Result>().any { it.stage == ResearchStage.COMMITTED })
            assertTrue(events.filterIsInstance<ResearchEvent.Result>().any { it.stage == ResearchStage.READY && it.projections > 1 })
            val text = root.listFiles()!!.joinToString { it.readText() }
            for (secret in listOf("old1.log", "parity-key", "parity-model", "inspect_mod", "Module 3", "too long", "mod3-result")) {
                assertFalse(secret in text)
            }
            broken.setEnabled(true)
            assertEquals(off, replay(broken))
            diskAvailable = true
            assertTrue(broken.read(committed.id, null, null, 1) { true }.lossesThisProcess > 0)
            println("C05.1 synthetic sliding + parity: off/on/fault ms=$times bytes=${root.listFiles()!!.filter { it.isFile }.sumOf { it.length() }}")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `C01 offline baseline matches recorded pre-refactor snapshot and anti-examples`() = compare("baseline.json")

    @Test
    fun `H03 replay of the same C01 tasks from immutable originals`() {
        originals = true
        compare("originals.json")
    }

    private fun compare(file: String) = runTest {
        val (backlog, backlogPerf) = runLongLoopComparison(ContextBaselineWorkloads.longLoopWithBacklog())
        val (sliding, slidingPerf) = runLongLoopComparison(ContextBaselineWorkloads.longLoopSlidingOneBatchPerStep())

        // Verify unmanaged 300K hard cap aborts instead of silently dropping work.
        assertEquals(24, backlog.getValue("unmanaged_400k").stepsCompleted)
        assertNull(backlog.getValue("unmanaged_400k").interruptedAtStep)
        assertNotNull(backlog.getValue("unmanaged_300k_hard_cap").interruptedAtStep)
        assertTrue(backlog.getValue("unmanaged_300k_hard_cap").stepsCompleted < 24)
        assertEquals(24, sliding.getValue("unmanaged_400k").stepsCompleted)
        assertNotNull(sliding.getValue("unmanaged_300k_hard_cap").interruptedAtStep)

        // Verify starting scale is around ~268K-275K and current auto completes all 24 steps.
        assertTrue(backlog.getValue("unmanaged_400k").startTokens in 265_000..280_000)
        assertTrue(sliding.getValue("unmanaged_400k").startTokens in 265_000..280_000)
        assertEquals(24, backlog.getValue("current_auto").stepsCompleted)
        assertEquals(24, sliding.getValue("current_auto").stepsCompleted)

        val snapshot = BaselineSnapshot(
            longLoopBacklog = backlog,
            longLoopSliding = sliding,
            compositeSession = runCompositeSessionBaseline(),
            c031MixedServerAndThought = runC031MixedServerAndThoughtBaseline(),
            c031StagedParallelTrim = runC031StagedParallelTrimBaseline(),
            c031AppendRestoresFolded = runC031AppendAfterFoldedBaseline(),
            perItemReferenceScaling = runPerItemReferenceScalingBaseline(),
            investigationHandoff = runInvestigationHandoffBaseline(),
            endToEndParity = runEndToEndTurnParityBaseline(),
        )

        println("=== C01_BASELINE_PERF backlog=$backlogPerf sliding=$slidingPerf ===")

        val resource = javaClass.classLoader?.getResource("context-c01-baseline/$file")
        if (resource == null) {
            println("=== C01_BASELINE_SNAPSHOT_BEGIN ===")
            println(prettyJson.encodeToString(snapshot))
            println("=== C01_BASELINE_SNAPSHOT_END ===")
            throw AssertionError("Missing app/src/test/resources/context-c01-baseline/$file; capture the printed snapshot.")
        }
        val expectedJson = resource.readText().trim()
        val frozen = prettyJson.decodeFromString<BaselineSnapshot>(expectedJson)
        // Preserve both frozen snapshots. Only the production automatic arm changes:
        // fixed eight, coarse cache reports, not the adaptive A/B/E experiment.
        val earlier = frozen.longLoopBacklog.getValue("current_auto")
        assertEquals(5, earlier.withinPreferenceSteps)
        val batched = earlier.copy(
            endTokens = 178773, minTokens = 89432, maxTokens = 271651, withinPreferenceSteps = 24,
            trimEvents = 1, totalTrimmedItems = 24, prefixRewrites = 8, fullCompileCount = 25, commitCount = 1,
            trajectory = listOf(271651, 89432, 93491, 97550, 101609, 105711, 109727, 113786,
                117845, 121904, 125963, 130065, 134081, 138140, 142199, 146258,
                150317, 154419, 158435, 162494, 166553, 170612, 174671, 178773),
        )
        // One fewer candidate compilation with this coarse report; same 19 edits and 24 items.
        val slidingAuto = frozen.longLoopSliding.getValue("current_auto").copy(fullCompileCount = 46)
        // Both fixtures introduce references at step 2. The optional tail costs 49 tokens
        // there only, even for sliding's other 18 cuts. A disappearing tail breaks one
        // additional step in this fixture's coarse prefix proxy, not actual calibration.
        val cue = ContextBaselineWorkloads.LOOKUP_CUE_TOKENS
        fun ContextBaselineWorkloads.LongLoopMetrics.withLookupCue() = copy(
            minTokens = minTokens + cue, prefixRewrites = prefixRewrites + 1,
            trajectory = trajectory.mapIndexed { i, n -> if (i == 1) n + cue else n },
        )
        val refs = ContextBaselineWorkloads.RECENT_REFS_TOKENS
        val withRecentRefs = batched.withLookupCue().run {
            copy(endTokens = endTokens + refs,
                trajectory = trajectory.mapIndexed { i, n -> if ((i + 1) % 6 == 0) n + refs else n })
        }
        val old = frozen.c031StagedParallelTrim
        val expected = frozen.copy(
            endToEndParity = frozen.endToEndParity.run {
                copy(turnWireDigests = turnWireDigests.take(2) + if (originals) "4428c2ac7d0a4cae" else "82f8a9fb22042770")
            },
            longLoopBacklog = frozen.longLoopBacklog + ("current_auto" to withRecentRefs),
            longLoopSliding = frozen.longLoopSliding + ("current_auto" to slidingAuto.withLookupCue()),
            compositeSession = frozen.compositeSession.copy(
                idlePreviewEstimatedNetTokens = if (originals) 35858 else 20735,
                idlePreviewRemainingTokens = if (originals) 19821 else 34944,
                idlePreviewTargetCount = if (originals) 50 else 44,
                // C10 classifies holds explicitly. ALL excludes no row: prose is kept,
                // signed/server groups are protocol-limited, and recent batches count once.
                idleDecisionCounts = mapOf("BODY_KEPT" to 8, "CURRENT" to 1, "RECENT_BATCH" to 8,
                    "PROTOCOL" to if (originals) 3 else 9, "TRIM" to if (originals) 50 else 44),
            ),
            c031MixedServerAndThought = frozen.c031MixedServerAndThought.mapValues { (name, item) ->
                if (!originals || name == "pure_local") item else item.copy(trimCount = 10,
                    afterTokens = 1578, afterWireBytes = 7566)
            },
            c031StagedParallelTrim = old.copy(afterStagedMaxTokens = old.directMaxTokens,
                afterStagedMaxWireBytes = old.directMaxWireBytes, afterSecondMaxTokens = old.directMaxTokens),
            c031AppendRestoresFolded = frozen.c031AppendRestoresFolded.run {
                if (!originals) this else copy(treatmentTokens = 2392, treatmentWireBytes = 9825,
                    treatmentOldPayloadInWire = false)
            },
        )
        println("C07.1E controls $file: " + backlog["current_auto"] + " / " + sliding["current_auto"] + " wire=" + fingerprint(outboundDigests.joinToString(":")))
        assertEquals("C01 with C03.1 representation, C07.1E automatic and C10 reason deltas", expected, snapshot)
        assertEquals(190, outboundDigests.size)
        val expectedWire = if (originals) "e97cb52832fe520599b8eecfda12f71e" else "433f936d2e82f99983066bec400350e1"
        assertEquals("C01 ordered HTTP bodies ($file)", expectedWire, fingerprint(outboundDigests.joinToString(":")))
    }
}
