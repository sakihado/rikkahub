package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.uuid.Uuid

class HistoryCandidateTest {
    private val source = ExecutionSource(Uuid.random(), ModelSnapshot("model", "A"), Uuid.random(), "A", "chat", "a")
    private val step = ModelStep(Uuid.random(), source)
    private val call = ResponseBlock.Call("provider", "write", "{}", requiresDecision = true)
    private val response = ModelResponse(step.id, listOf(call))
    private val answer = HistoryCandidate.answer(Uuid.random()).append(step, response)

    @Test fun `a projected message cannot be written back or treated as an executable call`() {
        val node = MessageNode(candidates = listOf(answer))
        val restored = JsonInstant.decodeFromString<MessageNode>(JsonInstant.encodeToString(node))
        assertEquals(node, restored)
        assertFalse(restored.currentMessage.getTools().single().needsLocalHandling)
        assertThrows(IllegalArgumentException::class.java) { restored.copy(messages = listOf(UIMessage.assistant("edit"))) }
        assertThrows(IllegalArgumentException::class.java) { ResponseBlock.Content(restored.currentMessage.parts.single()) }
    }

    @Test fun `invalid links and duplicate receipts are rejected even when protocol IDs match`() {
        val result = LocalResult(call.id, LocalResult.Outcome.SUCCESS, emptyList())
        val approved = CallDecision(call.id, ToolApprovalState.Approved)
        assertThrows(IllegalArgumentException::class.java) { answer.append(response.copy(id = Uuid.random())) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(result) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(approved, approved.copy(id = Uuid.random())) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(approved, result, result.copy(id = Uuid.random())) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(CallDecision(call.id, ToolApprovalState.Answered("yes"))) }
        val parallel = listOf(call, call.copy(name = "other"))
        assertThrows(IllegalArgumentException::class.java) { answer.copy(originals = listOf(step, response.copy(blocks = parallel))) }
    }

    @Test fun `existing response and report bytes require no backfill or new authority`() {
        val wire = JsonInstant.encodeToString(response)
        assertFalse("outputLimit" in wire)
        assertFalse(JsonInstant.decodeFromString<ModelResponse>(wire).outputLimit)
        assertFalse("outputRejected" in wire)
        val legacy = JsonInstant.encodeToString(response.copy(outputLimit = true))
        assertFalse("outputRejected" in legacy)
        assertEquals(legacy, JsonInstant.encodeToString(JsonInstant.decodeFromString<ModelResponse>(legacy)))
        val rejected = response.copy(outputRejected = true)
        assertEquals(rejected, JsonInstant.decodeFromString<ModelResponse>(JsonInstant.encodeToString(rejected)))
        val order = InputOrigin.Assignment(Uuid.random(), Uuid.random(), answer.id, step.executionId,
            "branch", call.id, Uuid.random())
        val old = """{"assignment":${JsonInstant.encodeToString(order)}}"""
        val decoded = JsonInstant.decodeFromString<InputOrigin.Report>(old)
        assertEquals(InputOrigin.Report(order), decoded)
        assertEquals(old, JsonInstant.encodeToString(decoded))
    }

    @Test fun `only actual user supplements bind once in order to a step of this answer`() {
        val input = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("same")))
        val next = input.copy(id = Uuid.random())
        val step2 = step.copy(id = Uuid.random(), supplements = listOf(input.id, next.id))
        assertThrows(IllegalArgumentException::class.java) { answer.append(next, input, step2) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(input, next) }
        assertThrows(IllegalArgumentException::class.java) { answer.append(step2) }
        val included = answer.append(input, next, step2)
        assertThrows(IllegalArgumentException::class.java) { included.append(step2.copy(id = Uuid.random())) }
    }
}
