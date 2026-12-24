package me.rerere.ai.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TypedToolTest {
    @Serializable
    private data class Args(@SerialName("file_id") val id: String, val count: Int = 1, val verbose: Boolean = false)

    private val fields = mapOf(
        "verbose" to ToolField("Details"),
        "file_id" to ToolField("ID"),
        "count" to ToolField("Size", 1..5),
    )
    private val tool = typedTool("read", "Read", Args.serializer(), fields, isReadOnly = true) {
        listOf(UIMessagePart.Text("${it.id}:${it.count}:${it.verbose}"))
    }

    @Test
    fun `wire schema follows serial names and defaults in declaration order`() = runTest {
        val schema = tool.parameters() as InputSchema.Obj
        assertSame(schema, tool.parameters())
        assertTrue(tool.isReadOnly)
        assertEquals(listOf("file_id", "count", "verbose"), schema.properties.keys.toList())
        assertEquals(json.parseToJsonElement("""{
            "type":"object", "required":["file_id"], "properties":{
                "file_id":{"type":"string","description":"ID"},
                "count":{"type":"integer","description":"Size","minimum":1,"maximum":5},
                "verbose":{"type":"boolean","description":"Details"}
            }}"""), json.encodeToJsonElement(InputSchema.serializer(), schema))
        val result = tool.execute(json.parseToJsonElement("""{"file_id":"A","count":"5","verbose":true}"""))
        assertEquals("A:5:true", (result.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `invalid fields fail closed even after approval and never echo the payload`() {
        for (input in listOf("{}", "[]", """{"file_id":null}""", """{"file_id":42}""",
            """{"file_id":"secret","verbose":[]}""", """{"file_id":"secret","count":0}""",
            """{"file_id":"secret","count":"not-a-number"}""")) {
            val call = UIMessagePart.Tool("id", "read", input, approvalState = ToolApprovalState.Approved)
            val rejected = checkNotNull(ApprovalGate.planLocal(call) { tool }?.rejection)
            assertFalse(rejected.reason.contains("secret"))
            assertTrue(tool.approvalPolicy!!(json.parseToJsonElement(input)) is Requirement.Reject)
        }
        assertTrue(tool.approvalPolicy!!(JsonPrimitive("other")) is Requirement.Reject)
    }

    @Test
    fun `execution preserves business failures and cancellation`() = runTest {
        val input = json.parseToJsonElement("""{"file_id":"A"}""")
        for (failure in listOf(IllegalArgumentException("business"), CancellationException("stop"))) {
            val failing = typedTool("fail", "Fail", Args.serializer(), fields) { throw failure }
            assertSame(failure, runCatching { failing.execute(input) }.exceptionOrNull())
        }
    }

    @Test
    fun `registration rejects metadata drift`() {
        for (bad in listOf(fields - "file_id", fields + ("typo" to ToolField("X")),
            fields + ("verbose" to ToolField("X", 1..5)))) {
            val error = runCatching { typedTool("x", "x", Args.serializer(), bad) { emptyList() } }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
    }
}
