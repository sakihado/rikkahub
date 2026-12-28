package me.rerere.rikkahub.data.ai.context

import java.io.EOFException
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.prepareForResume
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.BodySummary
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.service.interruptedReply
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReplayContinuityTest {
    @get:Rule val root = TemporaryFolder()
    private val params = TextGenerationParams(Model("test", abilities = listOf(ModelAbility.TOOL)), sessionId = "local")
    private val question = UIMessage.user("second question")
    private val turns = listOf(UIMessage.user("first question"), UIMessage.assistant("answer"), question)
    private val claude = ProviderSetting.Claude(apiKey = "fixture")
    private val responses = ProviderSetting.OpenAI(apiKey = "fixture", useResponseApi = true)
    private val sent = mutableListOf<String>()
    private var response = ""
    private val manager = ProviderManager(OkHttpClient.Builder().addInterceptor { chain ->
        sent += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        val type = if (response.startsWith("data:")) "text/event-stream" else "application/json"
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response.toResponseBody(type.toMediaType())).build()
    }.build(), null) { _, _ -> error("not an account") }

    private fun reload(message: UIMessage) = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(message))

    private suspend fun wire(route: ProviderSetting, messages: List<UIMessage>): String {
        response = """{"id":"last","content":[{"type":"text","text":"done"}],"stop_reason":"end_turn","status":"completed","output":[]}"""
        val step = StepRequest(messages.requestHistory(), params).measure(route, meter = AppRequestMeter).step
        manager.getProviderByType(route).generateText(route, step.messages, step.params)
        return sent.last()
    }

    @Test
    fun `Claude meters one request-only continuation after closed evidence but not native results`() = runTest {
        val target = params.copy(model = params.model.copy(modelId = "claude-sonnet-4-6"))
        response = """{"id":"last","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
        val unknown = UIMessagePart.Tool("old", "write", "{}", stepIndex = 1, retired = true, outcomeUnknown = true)
        val resumed = UIMessage.assistant("").copy(parts = listOf(unknown), committedPartCount = 1,
            stopReason = AssistantStopReason.RUNNING)
        suspend fun send(request: StepRequest): List<String> {
            manager.getProviderByType(claude).generateText(claude, request.messages, request.params)
            return JsonInstant.parseToJsonElement(sent.last()).jsonObject.getValue("messages").jsonArray
                .map { it.jsonObject.getValue("role").jsonPrimitive.content }
        }
        val request = StepRequest(listOf(question, resumed), target)
        val measured = request.measure(claude, meter = AppRequestMeter)
        val note = measured.step.messages.last()
        assertTrue(note.isSynthetic && note.role == MessageRole.USER)
        assertEquals(listOf("user", "assistant", "user"), send(measured.step))
        assertTrue(note.toText() in sent.last() && "Outcome unknown" in sent.last() && "tool_result" !in sent.last())
        val withoutNote = request.copy(messages = listOf(question, resumed.copy(stopReason = AssistantStopReason.COMPLETED)))
            .measure(claude, meter = AppRequestMeter)
        assertTrue(measured.budget.inputTokens > withoutNote.budget.inputTokens)
        assertTrue(measured.budget.bodyBytes > withoutNote.budget.bodyBytes)
        assertEquals(2, request.measure(responses, meter = AppRequestMeter).step.messages.size)

        val native = UIMessagePart.Tool("fresh", "lookup", "{}", stepIndex = 2, followingPartCount = 1,
            output = listOf(UIMessagePart.Text("found")))
        val next = resumed.copy(parts = listOf(unknown, native, UIMessagePart.Text("trailing")), committedPartCount = 3)
        val second = request.copy(messages = listOf(question, next)).measure(claude, meter = AppRequestMeter)
        assertEquals(listOf("user", "assistant", "user"), send(second.step))
        assertTrue("tool_result" in sent.last() && "found" in sent.last() && note.toText() !in sent.last())
    }

    @Test
    fun `only the current signed range survives exclusions including a known absent user`() = runTest {
        val tools = listOf(Tool("read", "fixture") { listOf(UIMessagePart.Text("returned")) })
        suspend fun step(name: String, base: UIMessage?, excluded: Set<Uuid>): UIMessage {
            response = """{"id":"$name","stop_reason":"tool_use","content":[
                {"type":"thinking","thinking":"","signature":"signed-$name"},
                {"type":"tool_use","id":"tool-$name","name":"read","input":{}}]}"""
            val history = if (base == null) turns else turns + checkNotNull(base.prepareForResume())
            val req = AgentRequest(manager.getProviderByType(claude), claude, history, tools, stream = false, maxSteps = 1)
            val result = runAgent(req, object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                    val active = ContextHistory(messages, ConversationContext(excludedMessages = excluded)).active
                    return StepRequest(active, params.copy(tools = tools)).measure(claude, meter = AppRequestMeter).step
                }
            }).last() as AgentEvent.Finished
            return reload(result.message)
        }
        val old = step("old", null, emptySet())
        val fresh = step("fresh", old, setOf(question.id))
        assertFalse("signed-old" in sent.last() || "second question" in sent.last())
        val next = step("next", fresh, setOf(question.id))
        assertTrue("signed-fresh" in sent.last() && "returned" in sent.last() && "signed-old" !in sent.last())
        assertEquals(listOf(question.id, turns.first().id), next.executionSegments.map { it.userAnchor })
        assertEquals(1, next.executionSegments.map { it.source }.distinct().size)
        val absent = step("absent", next, setOf(question.id, turns.first().id))
        assertTrue("signed-absent" in wire(claude, listOf(absent)))
        val restored = wire(claude, turns + absent)
        assertTrue("signed-old" in restored && "signed-fresh" !in restored && "signed-absent" !in restored)
        val unknown = absent.copy(executionSegments = absent.executionSegments.map { it.copy(noUserAnchor = false) })
        assertFalse("signed-absent" in wire(claude, listOf(unknown)))
    }

    @Test
    fun `interrupted stream keeps only committed sources across reload resume and history cuts`() = runTest {
        val google = ProviderSetting.Google(apiKey = "fixture", useInteractionsApi = false)
        val tools = listOf(Tool("read", "fixture") { listOf(UIMessagePart.Text("returned")) })
        val req = AgentRequest(manager.getProviderByType(google), google, turns, tools, stream = true)
        var committed: UIMessage? = null
        var preview: UIMessage? = null
        val failure = runCatching {
            runAgent(req, object : AgentHooks {
                override suspend fun onCheckpoint(message: UIMessage) { committed = message }
                override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                    val first = committed == null
                    val name = if (first) "confirmed" else "draft"
                    val parts = if (first) """{"toolCall":{"id":"s","toolType":"google_search","args":{}}},{"toolResponse":{"id":"s","toolType":"google_search","response":{"text":"result"}}},{"text":"original"},{"functionCall":{"id":"c","name":"read","args":{}}}"""
                        else """{"text":"preview-only"}"""
                    val finish = if (first) ", \"finishReason\":\"STOP\"" else ""
                    response = """data: {"candidates":[{"content":{"role":"model","parts":[$parts]},"groundingMetadata":{"groundingChunks":[{"web":{"uri":"https://$name.invalid/","title":"$name-title"}}]}$finish}]}""" + "\n\n"
                    return StepRequest(messages, params.copy(tools = tools)).measure(google, meter = AppRequestMeter).step
                }
            }).collect { if (it is AgentEvent.MessageUpdated) preview = it.message }
        }.exceptionOrNull()
        assertTrue(failure is EOFException)
        assertEquals(2, checkNotNull(preview).annotations.size)
        val stopped = reload(checkNotNull(preview).interruptedReply(committed, AssistantStopReason.ERROR))
        val resumed = checkNotNull(stopped.prepareForResume())
        for (reply in listOf(stopped, resumed)) {
            val body = wire(responses, ContextHistory(turns + reply, ConversationContext()).active)
            assertTrue("confirmed.invalid" in body && "confirmed-title" in body)
            assertFalse("draft" in body || "preview-only" in body)
        }
        val summary = ConversationContext(summaries = listOf(BodySummary(resumed.bodySource(), "summary only")))
        val reduced = wire(responses, ContextHistory(turns + resumed, summary).active)
        assertTrue("summary only" in reduced && "confirmed.invalid" !in reduced)
        val legacy = stopped.copy(annotations = checkNotNull(preview).annotations)
        assertFalse("draft" in wire(responses, turns + checkNotNull(legacy.prepareForResume())))
    }

    @Test
    fun `Responses result text and logs survive cross-channel and exact history reads without handles`() = runTest {
        response = """{"id":"r","status":"completed","output":[
            {"type":"file_search_call","id":"fs","status":"completed","queries":["private-query"],"results":[{"text":"visible hit","file_id":"private-file","attributes":{"text":"private-data"}}]},
            {"type":"code_interpreter_call","id":"ci","status":"completed","path":"private-path","container_id":"private-container","code":"private-code","outputs":[{"type":"logs","logs":"visible logs"},{"type":"image","logs":"private-other"}]}]}"""
        val reply = reload(manager.getProviderByType(responses).generateText(responses, turns, params).message)
        var selected = turns + reply
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(root.root), Uuid.random()) { selected }
        val body = wire(claude, selected)
        assertFalse("tool_use" in body || "private-" in body)
        for (text in listOf("visible hit", "visible logs")) {
            assertTrue(text in body)
            val page = reader.read(reader.search(text).hits.single().ref)
            assertTrue(text in page.content && "private-" !in page.toString())
        }
        selected = turns
        assertTrue(reader.search("visible").hits.isEmpty())
    }
}
