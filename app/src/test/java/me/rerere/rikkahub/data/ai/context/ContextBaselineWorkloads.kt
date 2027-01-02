package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.AppRequestMeter
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.workspaceTextPage
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.OkHttpClient
import okio.Buffer
import java.io.IOException
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Deterministic, offline synthetic workloads for the main-session context baseline (C01)
 * and subsequent comparisons in C03.1, C04, C06, C08, and C10.
 *
 * Uses zero real conversations, private wire captures, or paid network services.
 * All IDs, timestamps, and payloads are fixed so different batches and agents replay
 * the exact same business workload.
 */
internal object ContextBaselineWorkloads {
    val fixedTime = LocalDateTime(2026, 1, 15, 10, 0, 0)
    val fixedInstant = Instant.fromEpochMilliseconds(1_768_471_200_000L)

    fun fixedUuid(seed: Int): Uuid = Uuid.fromLongs(0x0000_0000_C010_0000L, seed.toLong())

    /** Deterministic ASCII block whose estimated token cost is exactly `(chars + 3) / 4`. */
    fun asciiBlock(tag: String, approxTokens: Int): String {
        val targetChars = approxTokens * 4
        val line = "$tag: metric=ok module=core_runtime step_trace_payload_0123456789abcdef\n"
        return buildString(targetChars + line.length) {
            while (length < targetChars) append(line)
        }.take(targetChars)
    }

    fun userMessage(seed: Int, text: String): UIMessage = UIMessage(
        id = fixedUuid(seed),
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = fixedTime,
    )

    fun assistantMessage(
        seed: Int,
        parts: List<UIMessagePart>,
        committed: Int = parts.size,
        stepCount: Int? = null,
        stopReason: AssistantStopReason? = AssistantStopReason.COMPLETED,
        segments: List<ExecutionSegment> = emptyList(),
    ): UIMessage = UIMessage(
        id = fixedUuid(seed),
        role = MessageRole.ASSISTANT,
        parts = parts,
        createdAt = fixedTime,
        committedPartCount = committed,
        stepCount = stepCount,
        stopReason = stopReason,
        executionSegments = segments,
    )

    fun shellCall(
        callId: String,
        stepIndex: Int,
        command: String,
        outputText: String,
        exitCode: Int = 0,
        inputExtra: String = "",
        scope: String? = "baseline-scope",
    ): UIMessagePart.Tool {
        val input = buildJsonObject {
            put("command", command)
            if (inputExtra.isNotEmpty()) put("script", inputExtra)
        }.toString()
        val output = buildJsonObject {
            put("exitCode", exitCode)
            put("success", exitCode == 0)
            put("stdout", outputText)
        }.toString()
        return UIMessagePart.Tool(
            toolCallId = callId,
            toolName = "workspace_shell",
            input = input,
            output = listOf(UIMessagePart.Text(output)),
            stepIndex = stepIndex,
            executionScope = scope,
            startedAt = fixedInstant,
            finishedAt = fixedInstant,
        )
    }

    fun readFileCall(
        callId: String,
        stepIndex: Int,
        path: String,
        content: String,
        startLine: Int = 1,
        limit: Int = 1000,
        scope: String? = "baseline-scope",
    ): UIMessagePart.Tool {
        val input = buildJsonObject {
            put("path", path)
            put("start_line", startLine)
            put("limit", limit)
        }.toString()
        val output = workspaceTextPage(path, content, startLine, limit)
        return UIMessagePart.Tool(
            toolCallId = callId,
            toolName = "workspace_read_file",
            input = input,
            output = listOf(UIMessagePart.Text(output)),
            stepIndex = stepIndex,
            executionScope = scope,
            startedAt = fixedInstant,
            finishedAt = fixedInstant,
        )
    }

    fun writeFileCall(
        callId: String,
        stepIndex: Int,
        path: String,
        summary: String,
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "workspace_write_file",
        input = buildJsonObject { put("path", path); put("content", summary) }.toString(),
        output = listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("path", path)
            put("sizeBytes", summary.length)
        }.toString())),
        stepIndex = stepIndex,
        executionScope = "baseline-scope",
        startedAt = fixedInstant,
        finishedAt = fixedInstant,
    )

    fun responsesServerSearch(id: String, query: String, snippet: String): UIMessagePart.ServerTool {
        val raw = buildJsonObject {
            put("type", "web_search_call")
            put("id", id)
            put("status", "completed")
            put("action", buildJsonObject {
                put("type", "search")
                put("query", query)
            })
            put("output", snippet)
        }
        return UIMessagePart.ServerTool(
            toolCallId = id,
            toolName = "web_search",
            status = ServerToolStatus.COMPLETED,
            output = JsonPrimitive(snippet),
            metadata = ServerToolMetadata(
                protocol = ServerToolProtocol.OPENAI_RESPONSES,
                call = raw,
            ).toMetadata(),
        )
    }

    fun defaultModel(
        idSeed: Int = 9001,
        modelId: String = "baseline-model",
        contextLength: Int = 1_000_000,
        providerInputLimit: Int? = 400_000,
        requestSizeLimitMb: Int = 16,
    ): Model = Model(
        id = fixedUuid(idSeed),
        modelId = modelId,
        displayName = modelId,
        contextLength = contextLength,
        contextLengthExplicit = true,
        providerInputLimit = providerInputLimit,
        requestSizeLimitMb = requestSizeLimitMb,
        abilities = listOf(ModelAbility.TOOL),
    )

    fun defaultResponsesProvider(idSeed: Int = 9101, apiKey: String = "baseline-a"): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            id = fixedUuid(idSeed),
            name = "BaselineOpenAI",
            apiKey = apiKey,
            useResponseApi = true,
            models = listOf(defaultModel()),
        )

    fun defaultChatProvider(idSeed: Int = 9102, apiKey: String = "baseline-chat"): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            id = fixedUuid(idSeed),
            name = "BaselineChat",
            apiKey = apiKey,
            useResponseApi = false,
            includeHistoryReasoning = false,
            models = listOf(defaultModel()),
        )

    fun defaultClaudeProvider(idSeed: Int = 9103, apiKey: String = "baseline-claude"): ProviderSetting.Claude =
        ProviderSetting.Claude(
            id = fixedUuid(idSeed),
            name = "BaselineClaude",
            apiKey = apiKey,
            models = listOf(defaultModel(idSeed = 9002, modelId = "baseline-claude-model")),
        )

    // Fixed schemas isolate the one new temporary message from changes to production tool descriptions.
    const val LOOKUP_CUE_TOKENS = 49
    // Increment over the existing progress note for three two-digit file steps in this fixture.
    const val RECENT_REFS_TOKENS = 54
    const val FOUR_REMINDERS_AND_LOOKUP = LOOKUP_CUE_TOKENS + 4 * RECENT_REFS_TOKENS

    fun baselineTools(): List<Tool> = listOf(
        Tool("workspace_read_file", "Read lines from a workspace file.") { error("offline") },
        Tool("workspace_shell", "Run a shell command in the workspace.") { error("offline") },
        Tool("conversation_history", "Search and read earlier conversation records.") { error("offline") },
        Tool(SESSION_STATE, "Update session working memory.") { error("offline") },
    )

    /** Capture the exact serialized HTTP wire body sent by ProviderManager without touching the network. */
    suspend fun captureWireBody(route: ProviderSetting, step: StepRequest): String {
        val posted = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            posted += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            throw IOException("captured")
        }.build()
        val manager = ProviderManager(client, null) { _, _ ->
            me.rerere.ai.provider.OAuthCredential(accessToken = "baseline-token")
        }
        val uncapped = step.copy(params = step.params.copy(model = step.params.model.copy(requestSizeLimitMb = 0)))
        val failure = runCatching {
            manager.getProviderByType(route).generateText(route, uncapped.messages, uncapped.params)
        }.exceptionOrNull()
        require(failure?.message == "captured") { "Expected capture sentinel, got $failure" }
        return posted.single()
    }

    // -------------------------------------------------------------------------
    // Workload 1 & 2: Two 24-step long loops (~268K start, ~4K growth/step, 272K pref)
    // -------------------------------------------------------------------------

    data class LongLoopWorkload(
        val name: String,
        val initialMessages: List<UIMessage>,
        val initialState: ConversationContext,
        val stepAdditions: List<UIMessagePart.Tool>,
        val preferenceTokens: Int = 272_000,
    )

    /**
     * Workload A ("已有大量可退出日志"):
     * Starts near ~268K with 22 old completed tool steps (~176K) already outside
     * `keepRecentAgentSteps = 8`, plus ~80K of recent batches and ~12K of early prose.
     * Then 24 consecutive steps each append ~4K of fresh tool output.
     */
    fun longLoopWithBacklog(): LongLoopWorkload {
        val earlyTurns = listOf(
            userMessage(100, "Investigate intermittent build failures across modules.\n" + asciiBlock("spec", 4_000)),
            assistantMessage(101, listOf(UIMessagePart.Text("Plan confirmed.\n" + asciiBlock("plan", 4_000)))),
            userMessage(102, "Proceed with systematic module-by-module verification.\n" + asciiBlock("constraints", 3_500)),
        )
        val oldTools = (1..22).map { step ->
            shellCall(
                callId = "backlog-$step",
                stepIndex = step,
                command = "./gradlew :mod$step:test",
                outputText = asciiBlock("backlog-log-$step", 7_950),
            )
        }
        val recentTools = (23..30).flatMap { step ->
            listOf(
                readFileCall(
                    callId = "recent-$step-a",
                    stepIndex = step,
                    path = "/workspace/src/Module${step}A.kt",
                    content = asciiBlock("recent-file-$step-a", 4_750),
                ),
                readFileCall(
                    callId = "recent-$step-b",
                    stepIndex = step,
                    path = "/workspace/src/Module${step}B.kt",
                    content = asciiBlock("recent-file-$step-b", 4_750),
                ),
            )
        }
        val reply = assistantMessage(
            seed = 103,
            parts = oldTools + recentTools,
            committed = oldTools.size + recentTools.size,
            stepCount = 30,
            stopReason = AssistantStopReason.RUNNING,
        )
        val additions = (31..54).map { step ->
            readFileCall(
                callId = "loop-a-$step",
                stepIndex = step,
                path = "/workspace/src/Step$step.kt",
                content = asciiBlock("loop-a-evidence-$step", 3_950),
            )
        }
        val state = ConversationContext(
            policy = ConversationContextPolicy(
                enabled = true,
                triggerTokens = 272_000,
                keepRecentAgentSteps = 8,
            ),
        )
        return LongLoopWorkload(
            name = "long_loop_backlog",
            initialMessages = earlyTurns + reply,
            initialState = state,
            stepAdditions = additions,
        )
    }

    /**
     * Workload B ("每步才滑出一批"):
     * Starts near ~268K with pinned core specification/prose (~235K) and 8 recent tool batches (~32K),
     * so 0 batches are trimmable at step 0, and each of the 24 steps (~4K each) pushes exactly one
     * ~4K batch out of `keepRecentAgentSteps = 8`.
     */
    fun longLoopSlidingOneBatchPerStep(): LongLoopWorkload {
        val spec = userMessage(200, "Core architecture specification (keep verbatim).\n" + asciiBlock("core-spec", 118_000))
        val design = assistantMessage(201, listOf(UIMessagePart.Text("Confirmed design baseline.\n" + asciiBlock("design-doc", 116_500))))
        val task = userMessage(202, "Audit all 24 call sites sequentially and verify each contract.")
        val recentTools = (1..8).map { step ->
            readFileCall(
                callId = "slide-init-$step",
                stepIndex = step,
                path = "/workspace/src/Init$step.kt",
                content = asciiBlock("slide-init-$step", 3_950),
            )
        }
        val reply = assistantMessage(
            seed = 203,
            parts = recentTools,
            committed = recentTools.size,
            stepCount = 8,
            stopReason = AssistantStopReason.RUNNING,
        )
        val additions = (9..32).map { step ->
            readFileCall(
                callId = "slide-step-$step",
                stepIndex = step,
                path = "/workspace/src/Slide$step.kt",
                content = asciiBlock("slide-step-$step", 3_950),
            )
        }
        val state = ConversationContext(
            policy = ConversationContextPolicy(
                enabled = true,
                triggerTokens = 272_000,
                keepRecentAgentSteps = 8,
            ),
            pins = setOf(spec.bodySource(), design.bodySource()),
        )
        return LongLoopWorkload(
            name = "long_loop_sliding",
            initialMessages = listOf(spec, design, task, reply),
            initialState = state,
            stepAdditions = additions,
        )
    }

    @Serializable
    data class LongLoopMetrics(
        val strategy: String,
        val stepsCompleted: Int,
        val interruptedAtStep: Int?,
        val startTokens: Int,
        val endTokens: Int,
        val minTokens: Int,
        val maxTokens: Int,
        val withinPreferenceSteps: Int,
        val trimEvents: Int,
        val totalTrimmedItems: Int,
        val summaryCalls: Int,
        val prefixRewrites: Int,
        val fullCompileCount: Int,
        val commitCount: Int,
        val trajectory: List<Int>,
    )

    // -------------------------------------------------------------------------
    // Workload 3: Composite long session with all 3 historical tool classes
    // -------------------------------------------------------------------------

    data class CompositeToolSession(
        val conversation: Conversation,
        val provider: ProviderSetting.OpenAI,
        val model: Model,
        val alreadyReferencedCount: Int,
        val stuckArgCharsApprox: Int,
    )

    /**
     * Combines all three historical tool patterns in one long session:
     * 1) Early 3 turns mixing Responses server search with local shell/read calls.
     * 2) Mid turns with 40 already-referenced calls (foldCall = false) still carrying large inline scripts.
     * 3) Late concentrated investigation (8 recent steps + untrimmed reads).
     */
    fun mixedHistoryCompositeSession(): CompositeToolSession {
        val model = defaultModel(idSeed = 9003, modelId = "composite-model", contextLength = 1_000_000, providerInputLimit = 600_000)
        val provider = defaultResponsesProvider(idSeed = 9104).copy(models = listOf(model))
        val source = provider.executionSource(model)
        val messages = mutableListOf<UIMessage>()
        val preTrimmed = mutableSetOf<TrimmedOutput>()

        // Early 3 turns: server search interleaved with local calls
        for (turn in 1..3) {
            val q = userMessage(300 + turn * 2, "Early research turn $turn: check upstream behavior and local code.")
            val parts = listOf(
                responsesServerSearch("srv-early-$turn", "query $turn", asciiBlock("srv-res-$turn", 900)),
                shellCall("early-local-$turn-a", 1, "rg pattern$turn", asciiBlock("early-out-$turn-a", 2_500)),
                readFileCall("early-local-$turn-b", 2, "/workspace/early/$turn.kt", asciiBlock("early-out-$turn-b", 2_500)),
                UIMessagePart.Text("Early turn $turn conclusion."),
            )
            val a = assistantMessage(
                seed = 301 + turn * 2,
                parts = parts,
                stepCount = 2,
                segments = listOf(ExecutionSegment(0, parts.size, source, userAnchor = q.id)),
            )
            messages += q
            messages += a
        }

        // Mid turns: 40 already-referenced tool calls that still carry ~1,200 chars of inline script args each
        val midQuestion = userMessage(320, "Run validation scripts across all 40 modules.")
        val scriptArg = asciiBlock("inline-script-body", 300) // 1,200 chars
        val midCalls = (1..40).map { i ->
            shellCall(
                callId = "mid-script-$i",
                stepIndex = i,
                command = "bash -euo pipefail -c '...'",
                outputText = asciiBlock("mid-output-$i", 1_200),
                inputExtra = scriptArg,
            )
        }
        val midReply = assistantMessage(
            seed = 321,
            parts = midCalls + UIMessagePart.Text("All 40 scripts finished."),
            stepCount = 40,
            segments = listOf(ExecutionSegment(0, midCalls.size + 1, source, userAnchor = midQuestion.id)),
        )
        midCalls.forEachIndexed { index, call ->
            preTrimmed += TrimmedOutput(
                messageId = midReply.id,
                toolCallId = call.toolCallId,
                partIndex = index,
                bytes = 4_800L,
                version = call.version(),
                manual = false,
                foldCall = false,
            )
        }
        messages += midQuestion
        messages += midReply

        // Late turn: concentrated investigation (12 steps; 8 recent protected, 4 older untrimmed)
        val lateQuestion = userMessage(330, "Now trace the remaining regression in detail.")
        val lateCalls = (1..12).map { i ->
            readFileCall(
                callId = "late-read-$i",
                stepIndex = i,
                path = "/workspace/late/File$i.kt",
                content = asciiBlock("late-code-$i", 1_800),
            )
        }
        val lateReply = assistantMessage(
            seed = 331,
            parts = lateCalls,
            committed = lateCalls.size,
            stepCount = 12,
            stopReason = AssistantStopReason.RUNNING,
            segments = listOf(ExecutionSegment(0, lateCalls.size, source, userAnchor = lateQuestion.id)),
        )
        messages += lateQuestion
        messages += lateReply

        val assistant = Assistant(id = fixedUuid(9201), name = "Baseline", chatModelId = model.id)
        val settings = Settings(
            assistantId = assistant.id,
            chatModelId = model.id,
            assistants = listOf(assistant),
            providers = listOf(provider),
        )
        val conversation = Conversation(
            id = fixedUuid(9301),
            assistantId = assistant.id,
            messageNodes = messages.map { it.toMessageNode() },
            contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 8),
                trimmed = preTrimmed,
            ),
        ).bindConfig(settings)

        return CompositeToolSession(
            conversation = conversation,
            provider = provider,
            model = model,
            alreadyReferencedCount = midCalls.size,
            stuckArgCharsApprox = midCalls.sumOf { it.input.length },
        )
    }

    // -------------------------------------------------------------------------
    // C03.1 Anti-examples 1, 2, 3
    // -------------------------------------------------------------------------

    /** Anti-example 1: 10 old local steps + server search variants + non-replayed plain thought. */
    fun c031MixedServerAndThought(
        serverPosition: Int?, // null = pure local, 4 = after step 4, 0 = at start
        includeNonReplayedThought: Boolean = false,
    ): ContextHistory {
        val question = userMessage(400, "Inspect all 10 build logs and summarize.")
        val oldSteps = (1..10).map { step ->
            shellCall("s-$step", step, "cat log-$step.txt", asciiBlock("shell-log-$step", 600))
        }
        val recent = shellCall("s-recent", 11, "cat latest.txt", asciiBlock("shell-latest", 600))
        val server = responsesServerSearch("srv-mix", "check docs", asciiBlock("srv-doc", 200))
        val parts = buildList {
            if (includeNonReplayedThought) {
                add(UIMessagePart.Reasoning("internal scratch thought not replayed by target"))
            }
            when (serverPosition) {
                null -> {
                    addAll(oldSteps)
                    add(recent)
                }
                0 -> {
                    add(server)
                    addAll(oldSteps)
                    add(recent)
                }
                else -> {
                    addAll(oldSteps.take(serverPosition))
                    add(server)
                    addAll(oldSteps.drop(serverPosition))
                    add(recent)
                }
            }
        }
        val reply = assistantMessage(401, parts, stepCount = 11)
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 1))
        return ContextHistory(listOf(question, reply), state)
    }

    /** Anti-example 2: parallel pair of large-script shell calls. */
    fun c031ParallelLargeScriptPair(): ContextHistory {
        val question = userMessage(410, "Run both verification scripts in parallel.")
        val bigScriptA = asciiBlock("script-a-source", 2_000) // ~8KB input
        val bigScriptB = asciiBlock("script-b-source", 2_000) // ~8KB input
        val callA = shellCall("par-a", 1, "bash script_a.sh", asciiBlock("out-a", 1_000), inputExtra = bigScriptA)
        val callB = shellCall("par-b", 1, "bash script_b.sh", asciiBlock("out-b", 1_000), inputExtra = bigScriptB)
        val recent = shellCall("par-recent", 2, "echo done", "ok")
        val reply = assistantMessage(411, listOf(callA, callB, recent), stepCount = 2)
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 1))
        return ContextHistory(listOf(question, reply), state)
    }

    /** Anti-example 3: 2 already-folded batches + subsequent append with or without server search. */
    fun c031AppendAfterFoldedBatches(appendServerSearch: Boolean): ContextHistory {
        val question = userMessage(420, "Continue analysis in the same reply.")
        val batch1 = shellCall("fold-1", 1, "run_check_1", asciiBlock("fold-1-out", 3_000), inputExtra = asciiBlock("fold-1-in", 1_000))
        val batch2 = shellCall("fold-2", 2, "run_check_2", asciiBlock("fold-2-out", 3_000), inputExtra = asciiBlock("fold-2-in", 1_000))
        val step3 = shellCall("keep-3", 3, "echo step3", asciiBlock("keep-3-out", 2_000))
        val step4 = shellCall("append-4", 4, "echo step4", "small ok")
        val parts = buildList {
            add(batch1)
            add(batch2)
            add(step3)
            if (appendServerSearch) add(responsesServerSearch("srv-late", "late query", "late snippet"))
            add(step4)
        }
        val reply = assistantMessage(421, parts, stepCount = 4, stopReason = AssistantStopReason.RUNNING)
        val folded = setOf(
            TrimmedOutput(reply.id, batch1.toolCallId, 0, 12_000L, batch1.version(), manual = true, foldCall = true),
            TrimmedOutput(reply.id, batch2.toolCallId, 1, 12_000L, batch2.version(), manual = true, foldCall = true),
        )
        val state = ConversationContext(
            policy = ConversationContextPolicy(enabled = true, keepRecentAgentSteps = 1),
            trimmed = folded,
        )
        return ContextHistory(listOf(question, reply), state)
    }

    // -------------------------------------------------------------------------
    // Workload 4: Per-item reference scaling in a design discussion (no summary)
    // -------------------------------------------------------------------------

    fun designDiscussionWithRoutineReads(routineReadCount: Int): ContextHistory {
        val q1 = userMessage(500, "Let's inspect the codebase and decide whether to isolate measurement before policy.")
        val routineCalls = (1..routineReadCount).map { i ->
            // Include same-path different versions and repeated call IDs cleanly
            val fileIndex = if (i % 5 == 0) 1 else i
            val content = if (i % 5 == 0) "version-$i\n" + asciiBlock("dup-read-$i", 260) else asciiBlock("read-$i", 260)
            readFileCall(
                callId = if (i % 10 == 0) "dup-call-id" else "read-$i",
                stepIndex = i,
                path = "/workspace/src/File$fileIndex.kt",
                content = content,
                startLine = 1,
                limit = 200,
            )
        }
        val necessaryWrite = writeFileCall(
            callId = "write-config",
            stepIndex = routineReadCount + 1,
            path = "/workspace/src/RequestMeter.kt",
            summary = "interface RequestMeter { ... }",
        )
        val necessaryFailure = shellCall(
            callId = "failed-test",
            stepIndex = routineReadCount + 2,
            command = "./gradlew :core:runtime:test",
            outputText = "FAILED: RequestMeterTest expected 42 actual 41\n" + asciiBlock("failure-tail", 180),
            exitCode = 1,
        )
        val userDecision = UIMessagePart.Tool(
            toolCallId = "ask-decision",
            toolName = "ask_user",
            input = """{"question":"Keep idle preview free of OCR?"}""",
            output = listOf(UIMessagePart.Text("Yes, idle preview must never run OCR or uploads.")),
            approvalState = ToolApprovalState.Answered("Yes, idle preview must never run OCR or uploads."),
            stepIndex = routineReadCount + 3,
            executionScope = "baseline-scope",
            startedAt = fixedInstant,
            finishedAt = fixedInstant,
        )
        val recent = readFileCall("final-read", routineReadCount + 4, "/workspace/src/Final.kt", "final line")
        val a1 = assistantMessage(
            seed = 501,
            parts = routineCalls + listOf(
                necessaryWrite,
                necessaryFailure,
                userDecision,
                recent,
                UIMessagePart.Text("Design rationale: separate protocol facts, request measurement, file access, and policy."),
            ),
            stepCount = routineReadCount + 4,
        )
        val q2 = userMessage(502, "Good. Let's now discuss the trade-offs of C02 without carrying all routine read logs.")
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 1))
        return ContextHistory(listOf(q1, a1, q2), state)
    }

    // -------------------------------------------------------------------------
    // Workload 5: Read-only investigation + interruption + cross-model handoff
    // -------------------------------------------------------------------------

    data class InvestigationHandoffFixture(
        val conversation: Conversation,
        val settings: Settings,
        val modelA: Model,
        val providerA: ProviderSetting.OpenAI,
        val modelB: Model,
        val providerB: ProviderSetting.Claude,
        val disprovingEvidence: String,
        val excludedCause: String,
        val disprovedHypothesis: String,
        val privateThoughtText: String,
        val privateEncryptedPayload: String,
    )

    fun readOnlyInvestigationInterruptedFixture(withWorkingNotes: Boolean): InvestigationHandoffFixture {
        val modelA = defaultModel(idSeed = 9010, modelId = "investigator-a")
        val providerA = defaultResponsesProvider(idSeed = 9110, apiKey = "key-a").copy(models = listOf(modelA))
        val modelB = defaultModel(idSeed = 9011, modelId = "investigator-b")
        val providerB = defaultClaudeProvider(idSeed = 9111, apiKey = "key-b").copy(models = listOf(modelB))
        val sourceA = providerA.executionSource(modelA)

        val excludedCause = "Ruled out Gradle wrapper mismatch (wrapper SHA verified identical)."
        val disprovedHypothesis = "Suspect KSP argument ordering causes cache miss."
        val disprovingEvidence = "KSP arguments are byte-identical across runs; actual cause is unstable buildTimestamp in generated manifest."
        val privateThoughtText = "PRIVATE_MODEL_A_THOUGHT_MUST_NOT_LEAK"
        val privateEncryptedPayload = "SEALED_RESPONSES_ENCRYPTED_REASONING_PAYLOAD_A"

        val t1User = userMessage(600, "Investigate why incremental Gradle cache misses on CI.")
        val t1Read = readFileCall("inv-r1", 1, "/workspace/gradle.properties", "org.gradle.caching=true\nkotlin.incremental=true")
        val t1Assistant = assistantMessage(
            seed = 601,
            parts = listOf(t1Read, UIMessagePart.Text("Caching flags are enabled; checking wrapper and KSP next.")),
            stepCount = 1,
            segments = listOf(ExecutionSegment(0, 2, sourceA, userAnchor = t1User.id)),
        )
        val t2User = userMessage(602, "Supplementary constraint: do not alter released Room schemas or Gradle wrapper version.")

        val thoughtA = UIMessagePart.Reasoning(
            reasoning = privateThoughtText,
            metadata = OpenAIReasoningMetadata(reasoningId = "rs_inv_a", encryptedContent = privateEncryptedPayload).toMetadata(),
        )
        val step1Read = readFileCall("inv-r2", 1, "/workspace/gradle/wrapper/gradle-wrapper.properties", "distributionSha256Sum=abc123")
        val step2Note = UIMessagePart.Tool(
            toolCallId = "inv-state",
            toolName = SESSION_STATE,
            input = buildJsonObject {
                put("action", "update")
                put("goal", "Find CI cache miss root cause without touching schemas or wrapper")
                put("progress", excludedCause)
                put("open", disprovedHypothesis)
            }.toString(),
            output = listOf(UIMessagePart.Text("Session change accepted.")),
            stepIndex = 2,
            executionScope = "scope-a",
            startedAt = fixedInstant,
            finishedAt = fixedInstant,
        )
        val step2DisproveRead = readFileCall(
            callId = "inv-r3",
            stepIndex = 2,
            path = "/workspace/build/reports/cache-diff.log",
            content = disprovingEvidence,
        )
        val replyParts = buildList {
            add(step1Read)
            add(thoughtA)
            if (withWorkingNotes) add(step2Note)
            add(step2DisproveRead)
        }
        val interruptedReply = assistantMessage(
            seed = 603,
            parts = replyParts,
            committed = replyParts.size,
            stepCount = 2,
            stopReason = AssistantStopReason.ERROR,
            segments = listOf(ExecutionSegment(0, replyParts.size, sourceA, userAnchor = t2User.id)),
        )
        val messages = listOf(t1User, t1Assistant, t2User, interruptedReply)
        val workChanges = if (!withWorkingNotes) emptyList() else {
            val tempHistory = ContextHistory(messages, ConversationContext())
            val noteIndex = replyParts.indexOf(step2Note)
            val version = checkNotNull(tempHistory.workSources.version(noteIndex + 1, messages.size))
            listOf(
                WorkChange(
                    branch = messages.map { it.id },
                    throughParts = noteIndex + 1,
                    version = version,
                    patch = WorkPatch(
                        goal = "Find CI cache miss root cause without touching schemas or wrapper",
                        progress = excludedCause,
                        open = disprovedHypothesis,
                    ),
                ),
            )
        }

        val assistant = Assistant(id = fixedUuid(9202), name = "Investigator", chatModelId = modelB.id)
        val settings = Settings(
            assistantId = assistant.id,
            chatModelId = modelB.id,
            assistants = listOf(assistant),
            providers = listOf(providerA, providerB),
        )
        // Conversation is now switched to Model B to continue the interrupted reply
        val conversation = Conversation(
            id = fixedUuid(9302),
            assistantId = assistant.id,
            messageNodes = messages.map { it.toMessageNode() },
            contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = true, keepRecentAgentSteps = 8),
                work = workChanges,
            ),
        ).bindConfig(settings)

        return InvestigationHandoffFixture(
            conversation = conversation,
            settings = settings,
            modelA = modelA,
            providerA = providerA,
            modelB = modelB,
            providerB = providerB,
            disprovingEvidence = disprovingEvidence,
            excludedCause = excludedCause,
            disprovedHypothesis = disprovedHypothesis,
            privateThoughtText = privateThoughtText,
            privateEncryptedPayload = privateEncryptedPayload,
        )
    }

    /** Convenience helper: compile a projection with a deterministic offline PromptCompiler (no OCR/books). */
    fun offlineCompiler(provider: ProviderSetting?, model: Model): PromptCompiler = PromptCompiler(
        prompt = "Baseline system instructions for offline verification.",
        memory = null,
        reminderMinutes = null,
        attachments = TurnAttachments(
            capabilities = me.rerere.ai.provider.ProviderCapabilities.resolve(provider, model),
            render = { _, _, _, _ -> error("unexpected visual book render") },
            ocr = { error("unexpected paid OCR") },
            read = { _, _ -> error("unexpected disk read") },
            mediaRevision = AppRequestMeter.files::mediaRevision,
        ),
    )

    /** Compute a deterministic reference string for a tool part on a message. */
    fun toolRef(message: UIMessage, partIndex: Int): String = historyRef(message.id, message.parts[partIndex])
}
