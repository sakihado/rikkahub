package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextManagerTest {
    private val policy = ConversationContextPolicy(triggerTokens = 500, keepRecentAgentSteps = 1)
    private val state = ConversationContext(policy = policy)
    private val oldBody = "a".repeat(9600)
    private val history = ContextHistory(listOf(UIMessage.user(oldBody), UIMessage.assistant("b"), UIMessage.user("c")), state)
    private val params = TextGenerationParams(model = Model(contextLength = 2048), maxTokens = 512)
    private fun ContextProjection.request(input: Int) = PreparedModelRequest(
        StepRequest(render(), params.copy(model = Model(contextLength = 8192))), RequestBudget(input, 1536, 0, Long.MAX_VALUE, reportedBase = input),
    )

    @Test
    fun `new chats follow the workload and legacy preferences cannot override provider limits`() = runTest {
        val defaults = ConversationContext().policy
        assertEquals(0, defaults.triggerTokens)
        val step = StepRequest(listOf(UIMessage.system("x".repeat(2000))), params)
        val measured = step.measure(null)
        assertSame(step, measured.step)
        assertEquals(1536, measured.budget.inputLimit)
        val window = ProtectionWindow(history, measured.budget)
        assertEquals("preference", window.limits.pressure(measured.budget))
        val adaptive = ProtectionWindow(ContextHistory(history.original, ConversationContext()), measured.budget)
        assertNull(adaptive.limits.pressure(measured.budget))
        assertEquals("window", adaptive.limits.pressure(measured.budget.copy(inputTokens = 1537)))
        assertEquals("bytes", adaptive.limits.pressure(measured.budget.copy(bodyLimit = 1024)))
    }

    @Test
    fun `recent growth and estimation error reserve runway instead of aiming for half the window`() {
        val source = ContextHistory(history.original, ConversationContext())
        val normal = RequestBudget(95_000, 100_000, 0, 100)
        val window = ProtectionWindow(source, normal)
        assertNull(window.limits.pressure(normal))
        val busy = ProtectionWindow(source, normal.copy(trend = InputTrend(growth = 4_000, error = 2_000)))
        assertEquals("headroom", busy.limits.pressure(normal))
        assertEquals(94_000, busy.target)
        assertNull(busy.limits.pressure(normal.copy(inputTokens = busy.target)))
        assertTrue(window.target > busy.target)
    }

    @Test
    fun `remeasure trims and only pay if still over limit`() = runTest {
        fun reply(id: String) = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Tool(
            toolCallId = id, toolName = "read", input = "{}", stepIndex = 1,
            output = listOf(UIMessagePart.Text("x".repeat(1024))),
        )))
        val source = ContextHistory(history.original.take(1) + reply("old") + UIMessage.user("next") + reply("recent"), state)
        var calls = 0
        suspend fun prepare(initial: Int, afterTrim: Int, fail: Boolean = false): PreparedContext {
            val manager = ContextManager(null) { projection, _ ->
                calls++
                // A just-proposed reference is not evidence for the compressor.
                val evidence = projection.messages.flatMap { it.getTools() }.single()
                assertFalse(evidence.isHistoryTrimmed())
                assertEquals("x".repeat(1024), (evidence.output.single() as UIMessagePart.Text).text)
                if (fail) error("offline")
                "done"
            }
            return manager.prepare(source, { if (!fail) throw it }) { projection ->
                val result = projection.request(when {
                    projection.checkpoint != null -> 250
                    projection.messages.flatMap { it.parts }.any { it.isHistoryTrimmed() } -> afterTrim
                    else -> initial
                })
                // Exercise handoff/fallback near a real input limit, not a free preference rewrite.
                result.copy(budget = result.budget.copy(inputLimit = if (initial == 900) 650 else 905))
            }
        }
        assertNull(prepare(499, 426).record)
        assertNull(prepare(500, 425).record) // equality is within preference
        assertEquals("trimmed", prepare(501, 425).record?.result)
        assertEquals(0, calls)
        val combined = prepare(900, 660)
        assertEquals(1, calls)
        assertEquals("handoff", combined.record?.result)
        assertEquals(660, combined.record?.afterTrim)
        assertEquals(250, combined.budget.inputTokens)
        assertEquals("old", combined.state.trimmed.single().toolCallId)
        assertEquals(1, combined.state.checkpoints.size)
        assertFalse(requireNotNull(combined.record).softRelaxed)
        val fallback = prepare(900, 640, fail = true)
        assertEquals(1, calls) // now fits: the remaining forecast alone cannot justify payment
        assertEquals(640, fallback.budget.inputTokens)
        assertEquals("old", fallback.state.trimmed.single().toolCallId)
        assertTrue(fallback.state.checkpoints.isEmpty())
        assertTrue(source.state.trimmed.isEmpty())
    }

    @Test
    fun `emergency trim restores normal protection when the next step still needs headroom`() = runTest {
        val old = UIMessagePart.Tool("old", "read", "{}", stepIndex = 1,
            output = listOf(UIMessagePart.Text("x".repeat(13000))))
        val recent = old.copy(toolCallId = "recent", stepIndex = 2, output = listOf(UIMessagePart.Text("ok")))
        val reply = UIMessage.assistant("").copy(parts = listOf(old, recent))
        val source = ContextHistory(history.original + reply, state.copy(policy = policy.copy(keepRecentAgentSteps = 2)))
        val manager = ContextManager(null) { projection, _ ->
            assertEquals(history.original.take(2), projection.messages)
            "summary"
        }
        val result = manager.prepare(source, { throw it }) { projection ->
            val input = when {
                projection.checkpoint != null -> 250
                projection.messages.last().parts.first().isHistoryTrimmed() -> 426
                // Even removing the entire first turn cannot relieve this overage.
                else -> 3600
            }
            projection.request(input).copy(budget = RequestBudget(input, 500, 0, Long.MAX_VALUE))
        }
        assertEquals("trimmed", result.record?.result)
        assertEquals("old", result.state.trimmed.single().toolCallId)
        assertEquals(recent, result.request.messages.last().parts.last())
    }

    @Test
    fun `same long assistant turn trims old groups before any summary and sends the measured request`() = runTest {
        val tools = listOf(1, 1, 2).mapIndexed { i, step ->
            UIMessagePart.Tool(
                toolCallId = "id-$i", toolName = "workspace_read_file", stepIndex = step, input = "{}",
                output = listOf(UIMessagePart.Text("x".repeat(5000))),
            )
        }
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = tools)
        val source = ContextHistory(history.original + reply, state)
        val manager = ContextManager(null) { _, _ -> error("unnecessary handoff") }
        var builds = 0
        var last: StepRequest? = null
        val prepared = manager.prepare(source, { throw it }) { projection ->
            builds++
            val trimmed = projection.messages.last().parts.count { it.isHistoryTrimmed() }
            projection.request(if (trimmed == 2) 400 else 1800).also { last = it.step }
        }
        assertEquals(2, builds)
        assertSame(last, prepared.request)
        assertEquals(2, prepared.state.trimmed.size)
        assertTrue(prepared.state.checkpoints.isEmpty())
        assertFalse(source.original.last().parts.any { it.isHistoryTrimmed() })
        val next = ContextHistory(history.original + reply.copy(parts = tools + UIMessagePart.Text("next")), prepared.state)
        assertEquals(2, next.active.last().parts.count { it.isHistoryTrimmed() })
    }

    @Test
    fun `compaction keeps independent stages and preserves the current user and reply`() = runTest {
        val source = ContextHistory(history.original + UIMessage.assistant("in progress".repeat(90)), state)
        val manager = ContextManager(null) { projection, _ ->
            assertEquals(listOf(oldBody, "b"), projection.messages.map { it.toText() })
            "summary one"
        }
        val result = manager.prepare(source, { throw it }) { it.request(if (it.checkpoint == null) 1600 else 420) }
        assertEquals(listOf("c", "in progress".repeat(90)), result.request.messages.drop(1).map { it.toText() })
        val extended = ContextHistory(source.original + UIMessage.user("d"), result.state)
        val second = ContextManager(null) { projection, _ ->
            assertNull(projection.checkpoint)
            assertFalse(projection.render().any { it.toText().contains("summary one") })
            assertEquals(listOf("c", "in progress".repeat(90)), projection.messages.map { it.toText() })
            "summary two"
        }.compact(extended, 1, "")
        assertEquals(listOf("summary one", "summary two"), second.stages.map { it.handoff })
        assertNull(second.checkpoint?.parentId)
        assertEquals(1, second.active.size)
    }

    @Test
    fun `failed handoff keeps original when possible but never dispatches an oversized request`() = runTest {
        val manager = ContextManager(null) { _, _ -> error("handoff failed") }
        var failure: Exception? = null
        val retry = manager.prepare(history, { throw it }, rejected = true) { it.request(1400) }
        assertSame(state, retry.state)
        assertEquals(history.original, retry.request.messages)
        // Ordinary preparation can still try a handoff and fall back on generation failure.
        val old = UIMessage.assistant("证".repeat(24000))
        val source = ContextHistory(listOf(UIMessage.user("past"), old, UIMessage.user("recent"),
            UIMessage.assistant("recent answer"), UIMessage.user("now")), state)
        val result = manager.prepare(source, { failure = it }) {
            val step = StepRequest(it.render(), TextGenerationParams(Model(contextLength = 64000)))
            val measured = step.measure(null)
            measured.copy(budget = measured.budget.copy(reportedBase = measured.budget.inputTokens))
        }
        assertEquals("handoff failed", failure?.message)
        assertSame(state, result.state)
        assertEquals(source.original, result.request.messages)
        assertTrue(runCatching { manager.prepare(history, {}) { it.request(1700) } }.isFailure)
        assertNull(history.checkpoint)
    }

    @Test
    fun `no safe cut protects the user and open tool and cannot spin`() = runTest {
        val pending = UIMessagePart.Tool(toolCallId = "pending", toolName = "read", input = "{}")
        val source = ContextHistory(listOf(UIMessage.user("keep"), UIMessage.assistant("").copy(parts = listOf(pending))), state)
        assertEquals(0, ContextPlanner.compactableCount(source.active, 0))
        val manager = ContextManager(null) { _, _ -> error("no safe range") }
        assertSame(state, manager.prepare(source, { throw it }) { it.request(510) }.state)
        assertTrue(runCatching { manager.prepare(source, {}) { it.request(2000) } }.isFailure)
    }

    @Test
    fun `single long turn hands off full batches and keeps original request and subsequent steps`() = runTest {
        val user = UIMessage.user("never lose this instruction")
        fun call(id: String, step: Int, following: Int = 0) = UIMessagePart.Tool(
            toolCallId = id, toolName = "test", input = "{}", stepIndex = step,
            followingPartCount = following, output = listOf(UIMessagePart.Text("done")),
        )
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            committedPartCount = 5,
            parts = listOf(call("a", 1), call("b", 1, 1), UIMessagePart.Text(oldBody), UIMessagePart.Text("recent"), call("c", 2)),
        )
        val source = ContextHistory(listOf(user, reply), state)
        val manager = ContextManager(null) { projection, _ ->
            assertEquals(user, projection.messages.first())
            assertEquals(reply.parts.take(3), projection.messages.last().parts)
            "step one complete"
        }
        val next = manager.prepare(source, { throw it }) { it.request(if (it.checkpoint == null) 1600 else 300) }
        assertEquals(user, next.request.messages[1])
        assertEquals(reply.parts.drop(3), next.request.messages.last().parts)
        val extended = reply.copy(parts = reply.parts + call("d", 3), committedPartCount = 6)
        val resumed = ContextHistory(listOf(user, extended), next.state)
        assertEquals(5, ContextPlanner.completedPrefix(resumed)?.throughParts)
        assertEquals(3, resumed.active.last().parts.size)
        assertNull(ContextHistory(listOf(UIMessage.user("different"), extended), next.state).checkpoint)
        val full = ContextHistory(resumed.original + UIMessage.user("next"), next.state).compacted(2, "finished")
        assertEquals("finished", full.checkpoint?.handoff)
        assertEquals(listOf("next"), full.active.map { it.toText() })
    }

    @Test
    fun `cancelled summary cannot fall through to a provider call`() = runTest {
        val manager = ContextManager(null) { _, _ -> throw CancellationException() }
        val error = runCatching { manager.prepare(history, {}) { it.request(1600) } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(history.state.checkpoints.isEmpty())
    }

    @Test
    fun `settled interrupted plain text reply can be compacted and records manual maintenance`() = runTest {
        val interrupted = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("r1"),
                UIMessagePart.Reasoning("r2"),
                UIMessagePart.Reasoning("r3"),
                UIMessagePart.Text("partial answer before network drop".repeat(40)),
            ),
            committedPartCount = 0,
            stopReason = me.rerere.ai.ui.AssistantStopReason.ERROR,
        )
        val turns = listOf(
            UIMessage.user("q1"),
            interrupted,
            UIMessage.user("q2"),
            UIMessage.assistant("a2"),
            UIMessage.user("q3"),
            UIMessage.assistant("a3"),
        )
        val source = ContextHistory(turns, state)
        assertTrue(source.statusFor(interrupted.id)!!.editable)
        assertEquals(4, ContextPlanner.compactableCount(source.modelBranch, 2))

        var capturedSource: List<UIMessage> = emptyList()
        val compacted = ContextManager(null) { projection, _ ->
            capturedSource = projection.messages
            "handoff covering interrupted turn"
        }.compact(source, keep = 2, instructions = "")

        assertEquals(4, compacted.checkpoint?.covered?.size)
        assertTrue(capturedSource[1].toText().contains("Assistant response ended early (ERROR)"))
        assertFalse(interrupted.toText().contains("Assistant response ended early"))
        assertEquals(listOf("q3", "a3"), compacted.active.map { it.toText() })
        val record = compacted.state.records.single()
        assertEquals("manual", record.reason)
        assertEquals("handoff", record.result)
        assertTrue(record.before > 0)

        val blocked = runCatching {
            ContextManager(null) { _, _ -> "unused" }.compact(source, keep = 6, instructions = "")
        }.exceptionOrNull()
        assertTrue(blocked is ContextStateException)
        assertEquals("NO_COMPACTABLE_HISTORY", (blocked as DiagnosticErrorCode).errorCode)
    }

    @Test
    fun `abandoned historical incomplete tool turn does not block later compaction while active or tail stays protected`() = runTest {
        val unfinishedTool = UIMessagePart.Tool(toolCallId = "abandoned", toolName = "read", input = "{}")
        val historicalInterrupted = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(unfinishedTool, UIMessagePart.Text("stopped before tool ran")),
            committedPartCount = 2,
            stopReason = me.rerere.ai.ui.AssistantStopReason.CANCELLED,
        )
        val messages = listOf(
            UIMessage.user("turn1"),
            historicalInterrupted,
            UIMessage.user("turn2"),
            UIMessage.assistant("answer2".repeat(120)),
            UIMessage.user("turn3"),
            UIMessage.assistant("answer3"),
        )
        val source = ContextHistory(messages, state)
        val compacted = ContextManager(null) { _, _ -> "handoff past abandoned tool" }
            .compact(source, keep = 2, instructions = "")

        assertEquals(4, compacted.checkpoint?.covered?.size)
        // Incomplete historical message is kept whole rather than stripped to a tool-only orphan
        val preserved = compacted.active.first { it.id == historicalInterrupted.id }
        assertEquals(historicalInterrupted.parts, preserved.parts)
        assertFalse(compacted.active.any { it.toText() == "answer2".repeat(120) })
        assertTrue(compacted.active.any { it.toText() == "answer3" })

        // Still-running or malformed uncommitted messages remain hard barriers
        val runningMidway = historicalInterrupted.copy(
            committedPartCount = 0,
            stopReason = me.rerere.ai.ui.AssistantStopReason.RUNNING,
        )
        val withRunning = ContextHistory(listOf(UIMessage.user("turn1"), runningMidway, UIMessage.user("turn2"), UIMessage.assistant("a2")), state)
        assertEquals(0, ContextPlanner.compactableCount(withRunning.modelBranch, 0))
    }
}
