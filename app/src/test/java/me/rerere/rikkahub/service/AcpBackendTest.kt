package me.rerere.rikkahub.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.withoutToolMirrors
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.acp.AcpConnection
import me.rerere.rikkahub.service.acp.AcpException
import me.rerere.rikkahub.service.acp.AcpFailure
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.rikkahub.service.acp.AcpSessionTransport
import me.rerere.workspace.WorkspaceStdio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each write unlocks just the following inbound frames. No replies are supplied before the
 * matching client request. Both the real UTF-8 framing and the direction of each ID are checked. */
internal class AgentPipe(name: String, private val adapt: (String) -> String = { it }) : WorkspaceStdio {
    private val tape = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/acp-v1/$name.json")).readText())
        .jsonObject.getValue("frames").jsonArray.map { it.jsonObject }
    private var cursor = 0
    val sent = CopyOnWriteArrayList<JsonObject>()
    val expected = tape.filter { it["from"] == JsonPrimitive("client") }.map { it.getValue("rpc").jsonObject }
    override val stdout = PipedInputStream(65536)
    private val feed = PipedOutputStream(stdout)
    override val stderr = ByteArrayInputStream("FAKE_SECRET\n".repeat(6000).toByteArray())
    var closed = false
    override val stdin = object : ByteArrayOutputStream() {
        override fun flush() {
            val data = toByteArray().decodeToString(throwOnInvalidSequence = true)
            reset()
            check(data.endsWith('\n') && data.count { it == '\n' } == 1)
            sent.add(Json.parseToJsonElement(data).jsonObject)
            cursor++
            while (cursor < tape.size && tape[cursor]["from"] == JsonPrimitive("agent")) {
                val frame = adapt(tape[cursor++].getValue("rpc").toString())
                if (frame.isEmpty()) { feed.close(); return }
                emit(frame)
            }
        }
    }
    fun emit(frame: String) {
        feed.write("$frame\n".toByteArray())
        feed.flush()
    }
    override fun close() {
        closed = true
        feed.close()
        stdout.close()
    }
    fun verify() {
        assertTrue(closed)
        assertEquals(expected, sent.toList())
        assertEquals(tape.size, cursor)
    }
}

class AcpBackendTest {
    private val input = listOf(UIMessage.user("Count"))
    private class Observer(val choose: String? = null) : TurnEventSink {
        val answers = mutableListOf<UIMessage>()
        val visible = mutableListOf<UIMessage>()
        val card = CompletableDeferred<AcpPermission>()
        val cleared = CompletableDeferred<Unit>()
        var localExecutions = 0
        var barriers = 0
        val review = me.rerere.rikkahub.service.acp.AcpReview()
        override fun permission(request: AcpPermission?) = review.offer(request).also {
            if (request == null) cleared.complete(Unit) else {
                card.complete(request)
                if (choose != null) {
                    val option = request.options.single { it.kind == choose }
                    assertFalse(review.select(request, option.copy()))
                    assertTrue(review.select(request, option))
                    assertFalse(review.select(request, option))
                }
            }
        }
        override suspend fun onEvent(event: TurnEvent) {
            when (event) {
                is TurnEvent.Finished -> answers += event.message
                is TurnEvent.PreviewUpdated -> visible += event.message
                is TurnEvent.StepCheckpointed -> {
                    assertEquals(visible.last(), event.message)
                    assertTrue(event.message.getTools().single().outcomeUnknown)
                    barriers++
                }
                is TurnEvent.Retrying -> error("ACP never retries")
            }
            val tools = (answers + visible).flatMap { it.getTools() }
            assertTrue(tools.all { it.owner == ToolExecutionOwner.ACP_REMOTE_AGENT && !it.isPending })
            // Put a counting executor behind the same projection used by the local backend.
            (answers + visible).withoutToolMirrors().flatMap { it.getTools() }.forEach { localExecutions++ }
            assertEquals(0, localExecutions)
        }
    }

    @Test fun `A1 authentication is terminal and distinct from protocol version and EOF`() = runBlocking {
        for (failure in listOf(AcpFailure.AUTH, AcpFailure.VERSION, AcpFailure.IO, AcpFailure.PROTOCOL)) {
            val pipe = AgentPipe("A1-auth") {
                when (failure) {
                    AcpFailure.VERSION -> it.replace("\"protocolVersion\":1", "\"protocolVersion\":2")
                    AcpFailure.IO -> ""
                    AcpFailure.PROTOCOL -> "FAKE_SECRET"
                    else -> it.replace("Authentication required", "FAKE_SECRET")
                }
            }
            val error = runCatching {
                AcpSessionTransport.connect({ pipe }) {
                    val conn = AcpConnection(it)
                    conn.initialize()
                    conn.session("/fixture", null)
                }
            }.exceptionOrNull() as AcpException
            assertEquals(failure, error.kind)
            assertFalse(error.stackTraceToString().contains("FAKE_SECRET"))
            if (failure == AcpFailure.AUTH) pipe.verify()
        }
    }

    @Test fun `A2 to A6 real adapter folds text thoughts and tool-only terminals without local dispatch`() = runBlocking {
        for (name in listOf("A2-message", "A3-thought", "A4-updates", "A5-allow", "A6-reject")) {
            val pipe = AgentPipe(name)
            val sink = Observer(when (name) { "A5-allow" -> "allow_once"; "A6-reject" -> "reject_once"; else -> null })
            withTimeout(5000) {
                AcpSessionTransport.connect({ pipe }) {
                    val conn = AcpConnection(it)
                    conn.initialize()
                    conn.session("/fixture", null).run(input, sink)
                }
            }
            pipe.verify()
            assertEquals(name == "A5-allow" || name == "A6-reject", sink.card.isCompleted)
            assertEquals(sink.card.isCompleted, sink.cleared.isCompleted)
            assertEquals(if (name == "A5-allow") 1 else 0, sink.barriers)
            val message = sink.answers.single()
            val parts = message.parts.map {
                when (it) {
                    is UIMessagePart.Text -> "text:${it.text}"
                    is UIMessagePart.Reasoning -> { assertEquals(null, it.metadata); "thought:${it.reasoning}" }
                    is UIMessagePart.Tool -> "${it.toolCallId}:${it.metadata!!["status"]!!.jsonPrimitive.content}"
                    else -> error("Unexpected part")
                }
            }
            val expected = when (name) {
                "A2-message" -> listOf("text:Two")
                "A3-thought" -> listOf("thought:Count", "text:Two", "thought:Check", "text:.")
                "A6-reject" -> listOf("t-1:failed")
                else -> listOf("t-1:completed")
            }
            assertEquals(expected, parts)
            assertTrue(sink.visible.all { it.getTools().size <= 1 })
            assertTrue(message.getTools().none { it.outcomeUnknown })
            if (name == "A4-updates") assertEquals(6, sink.visible.size)
        }
    }

    @Test fun `A7 stop cancels permission then drains late frames before next prompt`() = runBlocking {
        val pipe = AgentPipe("A7-cancel")
        val sink = Observer()
        withTimeout(5000) {
            AcpSessionTransport.connect({ pipe }) {
                val conn = AcpConnection(it)
                conn.initialize()
                val backend = conn.session("/fixture", null)
                coroutineScope {
                    val first = launch { backend.run(input, sink) }
                    sink.card.await()
                    first.cancelAndJoin()
                    assertTrue(sink.cleared.isCompleted)
                    backend.run(input, sink)
                }
            }
        }
        pipe.verify()
        assertFalse(sink.visible.any { it.toText().contains("late") })
        assertEquals("new", sink.answers.single().toText())
    }

    @Test fun `A8 repeated loads consume history silently and capability absence sends no load`() = runBlocking {
        for (canLoad in listOf(true, false)) {
            val pipe = AgentPipe(if (canLoad) "A8-load" else "A8-no-load")
            AcpSessionTransport.connect({ pipe }) {
                val conn = AcpConnection(it)
                conn.initialize()
                if (canLoad) repeat(2) { assertEquals("s-1", conn.session("/fixture", "s-1").sessionId) }
                else {
                    val failure = runCatching { conn.session("/fixture", "s-1") }.exceptionOrNull()
                    assertEquals(AcpFailure.RESET, (failure as AcpException).kind)
                }
            }
            pipe.verify()
        }
    }

    @Test fun `inbound status and withdrawal are processed while the user has not answered`() = runBlocking {
        val pipe = AgentPipe("A6-reject")
        val sink = Observer()
        withTimeout(5000) {
            AcpSessionTransport.connect({ pipe }) {
                val conn = AcpConnection(it)
                conn.initialize()
                val backend = conn.session("/fixture", null)
                coroutineScope {
                    val running = launch { backend.run(input, sink) }
                    val stale = sink.card.await()
                    pipe.emit("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"tool_call_update","toolCallId":"t-1","title":"changed","status":"in_progress"}}}""")
                    pipe.emit("""{"jsonrpc":"2.0","method":"$/cancel_request","params":{"id":"rpc-6"}}""")
                    sink.cleared.await()
                    assertFalse(sink.review.select(stale, stale.options.first()))
                    running.join()
                }
            }
        }
        val result = pipe.sent.single { "result" in it }
        assertEquals(JsonPrimitive("rpc-6"), result["id"])
        assertEquals(JsonPrimitive("cancelled"), result["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"])
        assertEquals(0, sink.barriers)
        assertTrue(sink.visible.any { it.getTools().singleOrNull()?.metadata?.get("status") == JsonPrimitive("in_progress") })
        val tool = sink.answers.single().getTools().single()
        assertEquals(JsonPrimitive("changed"), tool.metadata!!["title"])
        assertEquals(JsonPrimitive("read"), tool.metadata!!["kind"])
    }

    @Test fun `selection racing stop never emits a second response to the same request`() = runBlocking {
        withTimeout(15000) {
            repeat(30) {
                val pipe = AgentPipe("A5-allow")
                val sink = Observer()
                AcpSessionTransport.connect({ pipe }) {
                    val conn = AcpConnection(it)
                    conn.initialize()
                    val backend = conn.session("/fixture", null)
                    coroutineScope {
                        val turn = launch { backend.run(input, sink) }
                        val card = sink.card.await()
                        val click = async(Dispatchers.Default) { sink.review.select(card, card.options.first()) }
                        turn.cancelAndJoin()
                        click.await()
                    }
                }
                val reply = pipe.sent.single { "result" in it }
                assertEquals(JsonPrimitive(2), reply["id"])
                val outcome = reply.getValue("result").jsonObject.getValue("outcome").jsonObject
                if (outcome["outcome"] != JsonPrimitive("cancelled")) assertEquals(pipe.expected.last(), reply)
            }
        }
    }
}
