package me.rerere.rikkahub.service

import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.rikkahub.data.ai.tools.local.buildDebugActionTool
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class DebugSendRequestTest {
    private fun testAction() = ConversationAction.Send(listOf(me.rerere.ai.ui.UIMessagePart.Text("PING")))

    @Test
    fun `only a valid consumed proposal reaches the fake provider once`() = runTest {
        val observer = Uuid.random()
        val target = Uuid.random()
        val diagnostics = ChatDiagnostics(this) { File("unused") }
        val snapshot = DebugTargetSnapshot(target, "", model = "fake")
        diagnostics.authorize(observer, target, snapshot)
        val proposal = diagnostics.ensureProposal(observer, "tool-1", "d1", "PING", "first chunk", "9", testAction())
        val consumed = diagnostics.consumeProposal(observer, "tool-1", approved = true)
        assertEquals(proposal, consumed)

        val provider = CountingProvider()
        val observations = mutableListOf<AgentProgress>()
        var starts = 0
        val dispatched = dispatchApprovedDebugRequest(
            proposal = consumed!!,
            actualTargetId = target,
            authorized = true,
            persisted = true,
            modelAvailable = true,
            busy = false,
            currentVersion = "9",
        ) {
            starts++
            launch {
                val request = AgentRequest(
                    provider = provider,
                    providerSetting = ProviderSetting.OpenAI(),
                    messages = listOf(UIMessage.user("").copy(parts = (consumed.action as ConversationAction.Send).parts)),
                    tools = emptyList(),
                    stream = false,
                    retry = me.rerere.ai.agent.RetryPolicy.NONE,
                )
                val hooks = object : AgentHooks {
                    override fun onProgress(progress: AgentProgress) {
                        observations.add(progress)
                    }

                    override suspend fun prepareStep(messages: List<UIMessage>) =
                        StepRequest(messages, TextGenerationParams(model = Model(modelId = "fake")))
                }
                val result = runAgent(request, hooks).last() as AgentEvent.Finished
                assertEquals("PONG", result.message.toText())
            }
        }
        runCurrent()

        assertEquals(DebugDispatchResult.Accepted, dispatched)
        assertEquals(1, starts)
        assertEquals(1, provider.calls)
        assertEquals(
            listOf(AgentProgress.PREPARING_INPUT, AgentProgress.PROVIDER_CALL, AgentProgress.PROVIDER_RESULT),
            observations,
        )
        assertEquals("PING", provider.lastMessages.single().toText())
    }

    @Test
    fun `denied stale busy and unavailable targets never dispatch`() = runTest {
        val observer = Uuid.random()
        val target = Uuid.random()
        val snapshot = DebugTargetSnapshot(target, "", model = "fake")
        val diagnostics = ChatDiagnostics(this) { File("unused") }
        diagnostics.authorize(observer, target, snapshot)
        val proposal = diagnostics.ensureProposal(observer, "tool-1", "d1", "PING", "first chunk", "9", testAction())
        var dispatches = 0

        val results = listOf(
            dispatchApprovedDebugRequest(proposal, target, false, true, true, false, "9") { dispatches++ },
            dispatchApprovedDebugRequest(proposal, target, true, false, true, false, "9") { dispatches++ },
            dispatchApprovedDebugRequest(proposal, target, true, true, false, false, "9") { dispatches++ },
            dispatchApprovedDebugRequest(proposal, target, true, true, true, true, "9") { dispatches++ },
            dispatchApprovedDebugRequest(proposal, target, true, true, true, false, "10") { dispatches++ },
            dispatchApprovedDebugRequest(proposal, Uuid.random(), true, true, true, false, "9") { dispatches++ },
        )

        assertEquals(0, dispatches)
        assertEquals(
            listOf(
                DebugRequestStatus.DENIED,
                DebugRequestStatus.UNKNOWN,
                DebugRequestStatus.UNKNOWN,
                DebugRequestStatus.BUSY,
                DebugRequestStatus.STALE,
                DebugRequestStatus.DENIED,
            ),
            results.map { (it as DebugDispatchResult.Rejected).status },
        )
    }

    @Test
    fun `auto answer neither executes the debug function again nor approves another tool`() = runTest {
        val provider = CountingProvider()
        val debug = UIMessagePart.Tool("call", DEBUG_ACTION_TOOL_NAME, "{}", approvalState = ToolApprovalState.Pending)
        assertTrue(debug.isNewDebugCard(0, 0))
        assertFalse(debug.copy(outcomeUnknown = true).isNewDebugCard(0, 0))
        assertFalse(debug.copy(isInterrupted = true).isNewDebugCard(0, 0))
        assertFalse(debug.copy(interactionId = "fresh").isNewDebugCard(0, 1))
        val automatic = debug.copy(approvalState = ToolApprovalState.Answered("accepted"))
        val other = debug.copy(toolName = "unrelated", toolCallId = "other")
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model = Model(modelId = "fake")))
        }
        suspend fun resume(parts: List<UIMessagePart>): AgentEvent.Finished {
            val request = AgentRequest(
                provider = provider,
                providerSetting = ProviderSetting.OpenAI(),
                messages = listOf(UIMessage.user("test"), UIMessage.assistant("").copy(parts = parts)),
                tools = listOf(buildDebugActionTool()),
                stream = false,
                retry = me.rerere.ai.agent.RetryPolicy.NONE,
            )
            return runAgent(request, hooks).last() as AgentEvent.Finished
        }
        val paused = resume(listOf(automatic, other))
        assertTrue(paused.reason is AgentFinishReason.AwaitingApproval)
        assertEquals(0, provider.calls)
        val done = resume(listOf(automatic, other.copy(approvalState = ToolApprovalState.Answered("blue"))))
        assertEquals(AgentFinishReason.Completed, done.reason)
        assertEquals(1, provider.calls)
        val outputs = provider.lastMessages.last().getTools().map { (it.output.single() as UIMessagePart.Text).text }
        assertEquals(listOf("accepted", "blue"), outputs)
    }

    private class CountingProvider : Provider<ProviderSetting> {
        var calls = 0
        var lastMessages: List<UIMessage> = emptyList()

        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            calls++
            lastMessages = messages
            return TextGenerationResult(id = "fake", model = "fake", message = UIMessage.assistant("PONG"))
        }

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = flow { error("Unexpected streaming request") }
    }
}
