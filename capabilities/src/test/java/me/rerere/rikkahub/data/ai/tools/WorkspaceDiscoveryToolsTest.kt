package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.MAX_TOOL_OUTPUT_CHARS
import me.rerere.workspace.DiscoveryHit
import me.rerere.workspace.DiscoveryPage
import me.rerere.workspace.WorkspaceDiscovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceDiscoveryToolsTest {
    @Test
    fun `both tools inherit file approval and reject invalid scopes before asking`() {
        for (confirm in listOf(true, false)) {
            val tools = workspaceDiscoveryTools(confirm) { error("approval must not scan") }
            assertEquals(listOf("workspace_list_files", "workspace_search"), tools.map { it.name })
            for (tool in tools) {
                val gate = checkNotNull(tool.approvalPolicy)
                val valid = Json.parseToJsonElement("""{"query":"word"}""")
                assertTrue(tool.isReadOnly && tool.parallelRead?.invoke(valid) == true)
                assertEquals(if (confirm) Requirement.Confirm else Requirement.Allow, gate(valid))
                for (path in listOf("/root", "/workspace/../tmp", "/workspace2", "/sdcard")) {
                    assertTrue(gate(Json.parseToJsonElement("""{"query":"a","path":"$path"}""")) is Requirement.Reject)
                }
                assertTrue(gate(Json.parseToJsonElement("""{"query":"a","limit":101}""")) is Requirement.Reject)
            }
            val search = tools.last()
            assertEquals(listOf("query"), (search.parameters() as InputSchema.Obj).required)
            assertTrue(search.approvalPolicy!!(JsonObject(emptyMap())) is Requirement.Reject)
        }
    }

    @Test
    fun `default listing and literal query produce bounded intact JSON`() = runTest {
        val requests = mutableListOf<WorkspaceDiscovery>()
        val tools = workspaceDiscoveryTools(false) { request ->
            requests += request
            DiscoveryPage(List(100) { DiscoveryHit("/workspace/file$it", false, 8, "行\"".repeat(170)) }, 3, false)
        }
        assertEquals(1, tools.first().execute(JsonObject(emptyMap())).size)
        val args = Json.parseToJsonElement("""{"path":"/workspace/src","query":"[a.*]","ignore_case":true,"name":".kt","limit":100}""")
        val text = (tools.last().execute(args).single() as UIMessagePart.Text).text
        assertEquals(WorkspaceDiscovery("/workspace", false, "", 50), requests.first())
        assertEquals(WorkspaceDiscovery("/workspace/src", true, ".kt", 100, "[a.*]", true), requests.last())
        assertTrue(text.toByteArray().size <= MAX_TOOL_OUTPUT_CHARS)
        val result = Json.parseToJsonElement(text).jsonObject
        assertTrue(result.getValue("truncated").jsonPrimitive.boolean)
        assertTrue(result.getValue("results").jsonArray.size in 1..99)
        assertEquals("3", result.getValue("skipped").jsonPrimitive.content)
    }
}
