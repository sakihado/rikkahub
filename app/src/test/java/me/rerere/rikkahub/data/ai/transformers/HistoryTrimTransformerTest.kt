package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.model.ConversationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTrimTransformerTest {

    @Test
    fun `trimHistoryOutputs marks large tool outputs while skipping small ones and preserves signatures`() = runTest {
        val largeText = "x".repeat(4096)
        val smallText = "ok"
        val thoughtMeta = GoogleThoughtMetadata(thoughtSignature = "sig-gemini-123").toMetadata()
        val claudeReasoning = UIMessagePart.Reasoning(
            reasoning = "let me check",
            metadata = ClaudeReasoningMetadata(signature = "sig-claude-abc").toMetadata(),
        )

        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                claudeReasoning,
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "workspace_read_file",
                    input = """{"path":"/workspace/App.kt"}""",
                    output = listOf(UIMessagePart.Text(largeText)),
                    metadata = thoughtMeta,
                ),
                UIMessagePart.Tool(
                    toolCallId = "call_2",
                    toolName = "workspace_edit_file",
                    input = """{"path":"/workspace/App.kt"}""",
                    output = listOf(UIMessagePart.Text(smallText)),
                ),
                UIMessagePart.Text("All set!"),
            ),
        )

        val history = ContextHistory(listOf(message), ConversationContext()).manualTrim(null, 0)
        val trimmedMsg = history.active.single()
        val readTool = trimmedMsg.parts[1] as UIMessagePart.Tool
        val editTool = trimmedMsg.parts[2] as UIMessagePart.Tool

        assertTrue(readTool.isHistoryTrimmed())
        assertFalse(editTool.isHistoryTrimmed())
        // Local original output stays untouched for UI preview / citations
        assertEquals(largeText, (readTool.output.single() as UIMessagePart.Text).text)
        // Existing provider signature metadata must survive merging
        assertEquals("sig-gemini-123", readTool.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature)

        val transformed = applyHistoryTrim(listOf(trimmedMsg)).single()
        val transformedRead = transformed.parts[1] as UIMessagePart.Tool
        val placeholder = (transformedRead.output.single() as UIMessagePart.Text).text

        assertTrue(placeholder.contains("workspace_read_file"))
        assertTrue(placeholder.contains("/workspace/App.kt"))
        assertFalse(placeholder.contains("conversation_history") || placeholder.contains("history://"))
        assertTrue(placeholder.contains(historyRef(message.id, message.parts[1])))
        assertTrue(placeholder.length < 400)
        assertEquals("sig-gemini-123", transformedRead.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature)
        assertEquals("sig-claude-abc", transformed.parts[0].metadataAs<ClaudeReasoningMetadata>()?.signature)
        assertEquals(smallText, ((transformed.parts[2] as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text)
        assertEquals("All set!", (transformed.parts[3] as UIMessagePart.Text).text)

        // Restoring clears trim flag while retaining provider signature metadata
        val restored = ContextHistory(history.original, history.state.restore(message.id, "call_1"))
        val restoredRead = restored.active.single().parts[1] as UIMessagePart.Tool
        assertFalse(restoredRead.isHistoryTrimmed())
        assertEquals("sig-gemini-123", restoredRead.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature)
    }

    @Test
    fun `trimmed Claude server web search is replaced as whole text block without mutating encrypted payload`() = runTest {
        val encryptedBlob = "E".repeat(8192)
        val serverTool = UIMessagePart.ServerTool(
            toolCallId = "srvtoolu_1",
            toolName = "web_search",
            input = buildJsonObject { put("query", "kotlin multiplatform") },
            status = ServerToolStatus.COMPLETED,
            metadata = ServerToolMetadata(
                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                call = buildJsonObject {
                    put("type", "server_tool_use")
                    put("id", "srvtoolu_1")
                    put("name", "web_search")
                },
                result = buildJsonObject {
                    put("type", "web_search_tool_result")
                    put("encrypted_content", encryptedBlob)
                },
            ).toMetadata(),
        )
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(serverTool, UIMessagePart.Text("Search summary")),
        )

        val beforeEstimate = listOf(message).estimateRequestBytes(null.replayTarget(), AndroidRequestFiles)
        val trimmed = ContextHistory(listOf(message), ConversationContext()).manualTrim(null, 0).active.single()
        val afterEstimate = listOf(trimmed).estimateRequestBytes(null.replayTarget(), AndroidRequestFiles)
        assertTrue(afterEstimate.bytes < beforeEstimate.bytes - 7000)

        val stats = listOf(trimmed).inspectHistoryTrim(null)
        assertEquals(1, stats.totalCount)
        assertEquals(1, stats.trimmedCount)

        val transformed = applyHistoryTrim(listOf(trimmed)).single()
        assertEquals(2, transformed.parts.size)
        assertTrue(transformed.parts[0] is UIMessagePart.Text)
        val marker = (transformed.parts[0] as UIMessagePart.Text).text
        assertTrue("web_search" in marker && "COMPLETED" in marker && historyRef(message.id, serverTool) in marker)
        assertFalse("kotlin multiplatform" in marker || encryptedBlob in marker)
        assertTrue(encryptedBlob in serverTool.metadata.toString())
    }

    @Test
    fun `foreign or interleaved server blocks and unsent parsed output do not fund trims`() = runTest {
        val raw = buildJsonObject { put("type", "web_search_call"); put("id", "s") }
        val large = buildJsonObject { put("content", "x".repeat(6000)) }
        val item = UIMessagePart.ServerTool("s", "web_search", output = large, status = ServerToolStatus.COMPLETED,
            metadata = ServerToolMetadata(ServerToolProtocol.OPENAI_RESPONSES, call = raw).toMetadata())
        val anthropic = item.copy(metadata = ServerToolMetadata(ServerToolProtocol.ANTHROPIC_MESSAGES,
            call = raw, result = large).toMetadata())
        val google = item.copy(metadata = ServerToolMetadata(ServerToolProtocol.GOOGLE_INTERACTIONS,
            call = raw, result = large).toMetadata())
        fun history(vararg parts: UIMessagePart) = listOf(UIMessage.assistant("").copy(parts = parts.toList()))
        val responses = ProviderSetting.OpenAI(useResponseApi = true)
        // Unknown server history can fund only its readable evidence, not a sealed envelope.
        val opaque = item.copy(output = buildJsonObject { put("encrypted_content", "z".repeat(6000)) })
        assertTrue(history(opaque).inspectHistoryTrim(responses.replayTarget()).steps.isEmpty())
        assertTrue(history(anthropic).inspectHistoryTrim(responses.replayTarget()).steps.single().savedBytes > 5000)
        assertTrue(history(google).inspectHistoryTrim(null).steps.isEmpty())
        val claude = ProviderSetting.Claude()
        val params = TextGenerationParams(Model("claude"))
        val native = anthropic.copy(metadata = ServerToolMetadata(ServerToolProtocol.ANTHROPIC_MESSAGES,
            call = buildJsonObject { put("type", "server_tool_use"); put("id", "s") }, result = buildJsonObject {
                put("type", "web_search_tool_result"); put("tool_use_id", "s"); put("content", "x".repeat(6000))
            }).toMetadata())
        val signed = history(native).single().copy(executionSegments = listOf(ExecutionSegment(0, 1,
            claude.executionSource(params.model), noUserAnchor = true)))
        assertEquals(1, listOf(signed).inspectHistoryTrim(claude.replayTarget(params)).totalCount)
        assertTrue(history(anthropic, anthropic.copy(toolCallId = "other")).inspectHistoryTrim(claude.replayTarget(params)).steps.isEmpty())
        val thought = UIMessagePart.Reasoning("", metadata = ClaudeReasoningMetadata(redactedData = "sealed").toMetadata())
        assertTrue(history(thought, anthropic).inspectHistoryTrim(claude.replayTarget(params)).steps.isEmpty())
    }

    @Test
    fun `large signed input is not credited when only output can shrink`() = runTest {
        val tool = UIMessagePart.Tool("call", "workspace_edit_file", """{"text":"${"x".repeat(9000)}"}""",
            stepIndex = 1, metadata = GoogleThoughtMetadata("signed").toMetadata(),
            output = listOf(UIMessagePart.Text("""{"error":"${"z".repeat(800)}"}""")))
        val message = UIMessage.assistant("").copy(parts = listOf(tool))
        val history = listOf(message, UIMessage.user("next"))
        val step = history.inspectHistoryTrim(null).steps.single()
        assertFalse(step.foldCall)
        assertTrue(step.savedBytes in 1..800)
        val marked = message.copy(parts = listOf(tool.copy(metadata = buildJsonObject {
            put("trimmed", true)
            put("thoughtSignature", "signed")
            put("context_ref", historyRef(message.id, tool))
        })))
        val sent = applyHistoryTrim(listOf(marked)).single()
        assertEquals(tool.input, sent.getTools().single().input)
        assertEquals(step.savedBytes, listOf(message).estimateRequestBytes(null.replayTarget(), AndroidRequestFiles).bytes - listOf(sent).estimateRequestBytes(null.replayTarget(), AndroidRequestFiles).bytes)
        val noGain = tool.copy(output = listOf(UIMessagePart.Text("""{"error":"${"错".repeat(170)}"}""")))
        assertTrue(listOf(message.copy(parts = listOf(noGain))).inspectHistoryTrim(null).steps.isEmpty())
    }

    @Test
    fun `ask_user answers and user denied reasons are excluded from history trimming`() = runTest {
        val longAnswer = """{"answers":{"q1":"${"详细的业务说明与需求细节".repeat(40)}"}}"""
        val longDenyReason = "Tool execution denied by user. Reason: " + "不要改动数据库结构，请改用缓存层方案。".repeat(30)

        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "ask_1",
                    toolName = "ask_user",
                    input = """{"questions":[{"id":"q1","question":"请确认方案"}]}""",
                    output = listOf(UIMessagePart.Text(longAnswer)),
                    approvalState = ToolApprovalState.Answered(longAnswer),
                ),
                UIMessagePart.Tool(
                    toolCallId = "deny_1",
                    toolName = "workspace_shell",
                    input = """{"command":"rm -rf build"}""",
                    output = listOf(UIMessagePart.Text(longDenyReason)),
                    approvalState = ToolApprovalState.Denied(longDenyReason),
                ),
            ),
        )

        val stats = listOf(message).inspectHistoryTrim(null)
        assertEquals(0, stats.totalCount)
        assertEquals(0L, stats.activeBytes)

        val afterTrim = ContextHistory(listOf(message), ConversationContext()).manualTrim(null, 0).active.single()
        assertEquals(message, afterTrim)

        // Even if legacy metadata had trimmed=true on ask_user, transformer must keep user answer intact
        val forcedTrimMeta = HistoryTrimMetadata(trimmed = true, trimmedBytes = 1024L).toMetadata()
        val legacyMessage = message.copy(
            parts = listOf((message.parts[0] as UIMessagePart.Tool).copy(metadata = forcedTrimMeta)),
        )
        val transformed = applyHistoryTrim(listOf(legacyMessage)).single()
        val askOutput = ((transformed.parts[0] as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text
        assertEquals(longAnswer, askOutput)
    }

    @Test
    fun `manual trim uses the same post-handoff tail as preview`() = runTest {
        val messages = (1..21).map { number ->
            if (number % 2 == 1) {
                UIMessage.user("question $number")
            } else {
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call_$number",
                            toolName = "workspace_read_file",
                            input = """{"path":"/workspace/file_$number.kt"}""",
                            output = listOf(UIMessagePart.Text("content_$number:".repeat(120))),
                        )
                    ),
                )
            }
        }

        val keepRecent = 4
        val history = ContextHistory(messages, ConversationContext()).compacted(10, "prior work")
        val window = history.active
        val previewStats = window.inspectHistoryTrim(null)
        val cutoffIndex = (window.size - keepRecent).coerceAtLeast(0)
        val previewTargetIds = previewStats.steps
            .filter { it.messageIndex < cutoffIndex && !it.trimmed }
            .map { it.messageId }

        val actualTrimmedIds = history.manualTrim(null, keepRecent).state.trimmed.map { it.messageId }
        assertEquals(listOf(messages[11].id, messages[13].id, messages[15].id), actualTrimmedIds)
        assertEquals(previewTargetIds, actualTrimmedIds)
    }
}
