package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture integrity only. Phase 04 must run the same frames through the real backend. */
class AcpFixtureTest {
    private fun read(name: String): JsonObject {
        val resource = checkNotNull(javaClass.getResource("/acp-v1/$name.json"))
        return Json.parseToJsonElement(resource.readText()).jsonObject
    }

    private fun trace(name: String, load: Boolean = false, verify: Tape.() -> Unit) {
        val data = read(name)
        assertEquals(data, read(name))
        assertEquals("synthetic", data.text("source"))
        val tape = Tape(data)
        with(tape) {
            val init = request("initialize")
            assertEquals(JsonPrimitive(1), init.obj("params")["protocolVersion"])
            val handshake = response(init)
            assertEquals(JsonPrimitive(1), handshake["protocolVersion"])
            assertEquals(load, handshake.obj("agentCapabilities").getValue("loadSession").jsonPrimitive.boolean)
            verify()
            assertFalse("$name: trailing frames", frames.hasNext())
        }
    }

    @Test
    fun authenticationFailsAfterHandshake() = trace("A1-auth") {
        val error = response(request("session/new"), error = true)
        assertEquals(JsonPrimitive(-32000), error["code"])
        assertEquals(error["code"], expected["errorCode"])
        assertEquals(JsonPrimitive(false), expected["bound"])
    }

    @Test
    fun messageChunks() = trace("A2-message") {
        val turn = start()
        assertEquals(expected.strings("parts"), listOf("text:" + chunk() + chunk()))
        finish(turn)
    }

    @Test
    fun thoughtAndTextStayInterleaved() = trace("A3-thought") {
        val turn = start()
        val parts = listOf(
            "thought:" + chunk("agent_thought_chunk"), "text:" + chunk() + chunk(),
            "thought:" + chunk("agent_thought_chunk"), "text:" + chunk(),
        )
        assertEquals(expected.strings("parts"), parts)
        finish(turn)
    }

    @Test
    fun pendingAndRepeatedUpdatesWithoutPermission() = trace("A4-updates") {
        val turn = start()
        val id = tool()
        for (state in listOf("in_progress", "pending", "in_progress", "in_progress")) status(id, state)
        status(id, "completed")
        assertEquals(mapOf(id to JsonPrimitive("completed")), expected.obj("tools"))
        assertTrue(expected.strings("permissionKinds").isEmpty())
        finish(turn)
    }

    @Test
    fun allowWithOverlappingBidirectionalIds() = decision("A5-allow", "allow_once", "completed")

    @Test
    fun deniedToolWithoutAssistantText() = decision("A6-reject", "reject_once", "failed")

    private fun decision(name: String, kind: String, finalStatus: String) = trace(name) {
        val turn = start()
        val id = tool()
        val ask = permission(id)
        if (kind == "allow_once") assertEquals(turn["id"], ask["id"])
        assertEquals(kind, selectedKind(ask, response(ask)))
        assertEquals(listOf(kind), expected.strings("permissionKinds"))
        status(id, finalStatus)
        assertEquals(mapOf(id to JsonPrimitive(finalStatus)), expected.obj("tools"))
        assertTrue(expected.strings("parts").isEmpty())
        finish(turn)
    }

    private fun selectedKind(ask: JsonObject, reply: JsonObject): String {
        val selection = reply.obj("outcome")
        assertEquals("selected", selection.text("outcome"))
        val option = ask.obj("params").getValue("options").jsonArray.singleOrNull {
            it.jsonObject.getValue("optionId") == selection.getValue("optionId")
        }
        return requireNotNull(option) { "Missing or ambiguous optionId" }.jsonObject.text("kind")
    }

    @Test
    fun rejectsResponseIdWithDifferentJsonType() {
        val tape = Tape(read("A1-auth"))
        val init = tape.request("initialize")
        val wrongId = JsonObject(init + ("id" to JsonPrimitive("0")))
        assertThrows(AssertionError::class.java) { tape.response(wrongId) }
    }

    @Test
    fun rejectsPermissionKindInPlaceOfOptionId() = trace("A5-allow") {
        val turn = start()
        val call = tool()
        val ask = permission(call)
        val reply = response(ask)
        val wrong = JsonObject(reply.obj("outcome") + ("optionId" to JsonPrimitive("allow_once")))
        assertThrows(IllegalArgumentException::class.java) {
            selectedKind(ask, JsonObject(reply + ("outcome" to wrong)))
        }
        status(call, "completed")
        finish(turn)
    }

    @Test
    fun cancelPermissionThenStartFreshTurn() = trace("A7-cancel") {
        val turn = start()
        val ask = permission(tool())
        request("session/cancel", notification = true)
        val decision = response(ask).obj("outcome").text("outcome")
        assertEquals("cancelled", decision)
        assertEquals(listOf(decision), expected.strings("permissionKinds"))
        assertEquals(expected.text("lateText"), chunk())
        val first = response(turn).text("stopReason")
        val next = request("session/prompt")
        assertEquals(expected.text("nextText"), chunk())
        val stops = listOf(first, response(next).text("stopReason"))
        assertEquals(listOf("cancelled", "end_turn"), stops)
        assertEquals(expected.strings("stops"), stops)
    }

    @Test
    fun repeatedLoadWithThreeLocalPrefixes() = trace("A8-load", load = true) {
        val history = expected.strings("history")
        repeat(2) {
            val load = request("session/load")
            val user = chunk("user_message_chunk")
            val id = tool()
            status(id, "failed")
            assertEquals(history, listOf("user:$user", "tool:$id:failed", "text:" + chunk()))
            response(load)
        }
        val cases = expected.getValue("localCases").jsonArray.map { it.jsonObject }
        assertEquals(listOf("unchanged", "complete_tail", "invalidate"), cases.map { it.text("action") })
        assertEquals(history, cases[0].strings("local"))
        assertEquals(history.dropLast(1), cases[1].strings("local"))
        val edited = cases[2].strings("local")
        assertFalse(edited == history.take(edited.size))
    }

    @Test
    fun unsupportedLoadStopsAtHandshake() = trace("A8-no-load") {
        assertEquals("rebuild_after_confirmation", expected.text("action"))
    }

    private class Tape(data: JsonObject) {
        val expected = data.obj("expected")
        val frames = data.getValue("frames").jsonArray.iterator()

        private fun next(sender: String): JsonObject {
            val frame = frames.next().jsonObject
            assertEquals(sender, frame.text("from"))
            val rpc = frame.obj("rpc")
            assertEquals(JsonPrimitive("2.0"), rpc["jsonrpc"])
            return rpc
        }

        fun request(method: String, notification: Boolean = false): JsonObject {
            val fromAgent = method == "session/update" || method == "session/request_permission"
            val rpc = next(if (fromAgent) "agent" else "client")
            assertEquals(method, rpc.text("method"))
            assertEquals(!notification, "id" in rpc)
            assertFalse("result" in rpc || "error" in rpc)
            val params = rpc.obj("params")
            if (method != "initialize" && method != "session/new") assertEquals("s-1", params.text("sessionId"))
            if (method == "session/new" || method == "session/load") {
                assertTrue(params.text("cwd").startsWith("/"))
                assertTrue(params.getValue("mcpServers").jsonArray.isEmpty())
            }
            if (method == "session/prompt") {
                val prompt = params.getValue("prompt").jsonArray.single().jsonObject
                assertEquals("text", prompt.text("type"))
                assertTrue(prompt.text("text").isNotBlank())
            }
            return rpc
        }

        fun response(request: JsonObject, error: Boolean = false): JsonObject {
            val rpc = next(if (request.text("method") == "session/request_permission") "client" else "agent")
            assertEquals(request.getValue("id"), rpc.getValue("id"))
            assertEquals(setOf("jsonrpc", "id", if (error) "error" else "result"), rpc.keys)
            return rpc.obj(if (error) "error" else "result")
        }

        fun start(): JsonObject {
            assertEquals("s-1", response(request("session/new")).text("sessionId"))
            return request("session/prompt")
        }

        fun finish(turn: JsonObject) {
            assertEquals("end_turn", response(turn).text("stopReason"))
            assertEquals("end_turn", expected.text("stop"))
        }

        private fun update(type: String): JsonObject {
            val update = request("session/update", notification = true).obj("params").obj("update")
            assertEquals(type, update.text("sessionUpdate"))
            return update
        }

        fun chunk(type: String = "agent_message_chunk"): String {
            val content = update(type).obj("content")
            assertEquals("text", content.text("type"))
            return content.text("text")
        }

        fun tool(): String {
            val tool = update("tool_call")
            assertEquals("pending", tool.text("status"))
            return tool.text("toolCallId")
        }

        fun status(id: String, status: String) {
            val update = update("tool_call_update")
            assertEquals(id, update.text("toolCallId"))
            assertEquals(status, update.text("status"))
        }

        fun permission(id: String): JsonObject {
            val rpc = request("session/request_permission")
            assertEquals(id, rpc.obj("params").obj("toolCall").text("toolCallId"))
            return rpc
        }
    }
}

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.obj(key: String) = getValue(key).jsonObject
private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
