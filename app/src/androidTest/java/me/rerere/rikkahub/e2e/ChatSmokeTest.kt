package me.rerere.rikkahub.e2e

import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.*
import android.os.Build
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.FailureOrigin
import me.rerere.baselineprofile.MockOpenAIServer
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ConversationFacade
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeBooleanPreference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

/** Opt-in only. CI invokes the phases separately, with an explicit force-stop in between. */
@RunWith(AndroidJUnit4::class)
class ChatSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device by lazy { UiDevice.getInstance(instrumentation) }
    private val evidence = File(context.filesDir, "smoke")
    private val turns = listOf(
        "First101" to "ReplyFirst101",
        "Hold202" to "Partial202",
        "Edited303" to "ReplyEdited303",
        "Last404" to "ReplyLast404",
    )
    private val history = turns.flatMap { (question, answer) ->
        listOf("user:$question", "assistant:$answer")
    }
    private val interrupted = history + listOf("user:Drop505", "assistant:Broken505")
    private val rejected = interrupted + "user:Gateway502"
    private val phase = InstrumentationRegistry.getArguments().getString("smokePhase")
    private val originals = instrumentation is OriginalHistoryRunner
    private val submitted = CountDownLatch(1)

    // Only the UI can release a scripted stream. The instrumentation deadline owns the
    // timeout; closing this socket early would simulate an unrelated EOF and retry.
    private fun CountDownLatch.awaitUi() {
        check(await(240, TimeUnit.SECONDS)) { "UI never released the scripted stream" }
    }
    private val extra = listOf("user:Check606", "assistant:Reading606", "tool:clock606", "user:Limit616",
        "assistant:Answer606", "user:Queue707", "assistant:Done707", "user:Follow808", "assistant:Reply808")
    private val seenErrors = CopyOnWriteArrayList<ChatError>()
    private val partialVisible = CountDownLatch(1)
    private val original = "Draft303"
    private val disconnected = CountDownLatch(1)
    private var requestCount = 0

    private fun step(name: String) {
        Log.i("ChatSmoke", name)
        File(evidence, "steps.txt").appendText("$name\n")
    }

    private fun snapshot(name: String) {
        check(device.takeScreenshot(File(evidence, "$name.png")))
        device.dumpWindowHierarchy(File(evidence, "$name.xml"))
    }

    private fun node(selector: BySelector, timeout: Long = 20_000): androidx.test.uiautomator.UiObject2 {
        device.wait(Until.findObject(selector), timeout)?.let { return it }
        // The hosted launcher can block the model OR a later reply. "Wait" let the same
        // ANR immediately reclaim focus in run 53025216500. Only close that launcher on the
        // disposable AVD. Preserve evidence and repeat only the read, never the prior action.
        val hosted = InstrumentationRegistry.getArguments().getString("hostedMockAvd") == "1"
        check(phase != "live" && hosted) { "Missing UI: $selector" }
        val panel = By.pkg("android").res("android:id/parentPanel").hasDescendant(
            By.res("android:id/alertTitle").text("Pixel Launcher isn't responding"),
        )
        val close = device.findObject(panel)?.findObject(
            By.res("android:id/aerr_close").text("Close app").enabled(true).clickable(true),
        ) ?: error("Missing UI: $selector")
        snapshot("launcher")
        step("Pixel Launcher ANR: dismiss launcher on hosted AVD; repeat UI lookup only")
        close.click()
        check(device.wait(Until.gone(panel), 5_000)) { "Pixel Launcher ANR still blocking chat" }
        return checkNotNull(device.wait(Until.findObject(selector), timeout)) { "Missing UI after launcher ANR: $selector" }
    }

    // The clickable Box owns the test tag; its Icon describes the current action.
    private fun clickComposerAction(label: Int) {
        val icon = By.desc(context.getString(label))
        node(By.res("chat_send_button").enabled(true).clickable(true).hasDescendant(icon)).click()
    }

    private fun send(message: String) {
        step("send $message")
        val input = node(By.res("chat_input"))
        input.click()
        input.text = message
        node(By.res("chat_input").textContains(message))
        clickComposerAction(R.string.send)
    }

    // Retain role and order, but never export unrecognised text, headers or system prompts.
    private fun marker(message: JSONObject): String? {
        val role = message.optString("role")
        if (role == "system") return null
        if (originals && role == "tool" && message.optString("tool_call_id") == "clock606" &&
            message.optString("content").contains("timestamp_ms")) return "tool:clock606"
        if (role !in setOf("user", "assistant")) return "unexpected"
        if (message.has("tool_calls")) {
            val calls = message.getJSONArray("tool_calls")
            if (!originals || calls.length() != 1 || calls.getJSONObject(0).getString("id") != "clock606" ||
                calls.getJSONObject(0).getJSONObject("function").getString("name") != "get_time_info") return "unexpected"
        }
        val text = when (val content = message.opt("content")) {
            is String -> content
            is JSONArray -> (0 until content.length()).joinToString("") { index ->
                val part = content.optJSONObject(index)
                if (part?.optString("type") == "text") part.optString("text") else "unexpected"
            }
            else -> "unexpected"
        }
        return "$role:$text".takeIf { it in rejected || it == "user:$original" || originals && it in extra } ?: "unexpected"
    }

    @Synchronized
    private fun reply(request: JSONObject): MockOpenAIServer.Reply {
        val turn = requestCount++
        val messages = request.getJSONArray("messages")
        val actual = (0 until messages.length()).mapNotNull { marker(messages.getJSONObject(it)) }
        val expected = when {
            phase == "chat" && turn in turns.indices -> history.take(2 * turn + 1)
            phase == "disconnect" && turn == 0 -> interrupted.dropLast(1)
            phase == "gateway" && turn == 0 -> rejected
            phase == "supplement" && turn in 0..2 -> rejected + extra.take(listOf(1, 4, 6)[turn])
            phase == "verify" && turn == 0 -> rejected + extra.take(8)
            else -> null
        }
        val valid = request.optBoolean("stream") && request.optString("model") == "mock-model" &&
            (if (originals) request.optJSONArray("tools").toString().contains("get_time_info") else !request.has("tools")) &&
            actual == expected
        File(evidence, "requests.jsonl").appendText(
            JSONObject().put("phase", phase).put("history", JSONArray(actual)).put("valid", valid).toString() + "\n"
        )
        if (!valid) return MockOpenAIServer.Stream("UnexpectedRequest")
        if (phase == "supplement") return when (turn) {
            0 -> MockOpenAIServer.TimeCall { submitted.awaitUi() }
            1 -> MockOpenAIServer.Stream("Answer606")
            else -> MockOpenAIServer.Stream("Done707")
        }
        if (phase == "verify") return MockOpenAIServer.Stream("Reply808")
        if (phase == "gateway") return MockOpenAIServer.BadGateway
        if (phase == "disconnect") return MockOpenAIServer.Reset("Broken505") {
            partialVisible.awaitUi()
        }
        val (question, answer) = turns[turn]
        return if (question == "Hold202") MockOpenAIServer.Stream(answer) { disconnected.countDown() }
            else MockOpenAIServer.Stream(answer)
    }

    private fun seed(live: Boolean = false) = runBlocking {
        val model = if (live) Model(modelId = "deepseek-flash", displayName = "LiveFlash")
            else if (originals) Model(modelId = "mock-model", displayName = "SmokeModel", abilities = listOf(ModelAbility.TOOL))
            else Model(modelId = "mock-model", displayName = "SmokeModel")
        val assistant = Assistant(
            name = "Smoke", localTools = if (originals) listOf(LocalToolOption.TimeInfo) else emptyList(), mcpServers = emptySet(),
            enabledSkills = emptySet(), enableWebSearch = false, enableMemory = false,
        )
        val provider = ProviderSetting.OpenAI(
            name = if (live) "Live" else "Smoke", apiKey = "mock", models = listOf(model),
            baseUrl = "http://127.0.0.1:${MockOpenAIServer.PORT}/v1",
        )
        GlobalContext.get().get<SettingsStore>().update { settings ->
            settings.copy(
                assistants = listOf(assistant), assistantId = assistant.id,
                providers = listOf(provider), chatModelId = model.id, fastModelId = model.id,
                firstChatModels = emptyMap(), enableAutoTitle = false, enableSuggestion = false,
                networkSetting = if (live) settings.networkSetting.copy(enableAutoRetry = false) else settings.networkSetting,
            )
        }
        context.writeBooleanPreference("create_new_conversation_on_start", false)
    }

    private fun chat() {
        node(By.textContains("SmokeModel"))
        send("First101")
        node(By.textContains("ReplyFirst101"))
        node(By.res("chat_send_button").enabled(false))
        send("Hold202")
        node(By.textContains("Partial202"))
        send(original)
        node(By.text("1. $original"))
        send("Last404")
        node(By.text("2. Last404"))
        step("stop")
        check(disconnected.count == 1L)
        clickComposerAction(R.string.stop)
        check(disconnected.await(15, TimeUnit.SECONDS)) { "Stream was not cancelled" }
        val resume = By.text(context.getString(R.string.chat_page_queue_resume))
        node(resume)
        node(By.text(context.getString(R.string.agent_draft)))
        snapshot("paused")
        step("edit")
        val queue = node(By.res("chat_message_queue"))
        queue.findObjects(By.text(context.getString(R.string.edit))).minBy { it.visibleBounds.top }.click()
        node(By.text(original)).text = "Edited303"
        node(By.text("Edited303"))
        node(By.text(context.getString(R.string.chat_page_save))).click()
        node(By.text("1. Edited303"))
        node(By.text("2. Last404"))
        synchronized(this) { assertEquals(2, requestCount) }
        step("resume")
        node(resume).click()
        node(By.textContains("ReplyLast404"))
        node(By.res("chat_send_button").enabled(false))
        check(!device.hasObject(By.res("chat_message_queue")))
        synchronized(this) { assertEquals(turns.size, requestCount) }
        File(evidence, "conversation").writeText(checkNotNull(context.readStringPreference("lastConversationId")))
    }

    // Seed a confirmed row before the harness force-stops the app. Opening the same chat must
    // show that identity as pending, without changing the four-request history or starting work.
    private fun pendingAcrossRestart(seed: Boolean) = runBlocking {
        val id = Uuid.parse(File(evidence, "conversation").readText())
        val repo = GlobalContext.get().get<ConversationRepository>()
        val marker = File(evidence, "pending-id")
        if (seed) {
            val pending = me.rerere.rikkahub.data.model.QueuedInput(
                Uuid.random(), listOf(UIMessagePart.Text("Paused919")), false,
            )
            check(repo.readQueue(id).isEmpty())
            repo.changeQueue(id, null, pending)
            marker.writeText(pending.id.toString())
        } else {
            node(By.text("1. Paused919"))
            node(By.text(context.getString(R.string.chat_page_queue_resume)))
            val facade = GlobalContext.get().get<ConversationFacade>()
            val state = facade.getInboxFlow(id).value
            val item = state.messages.single()
            check(state.paused && !item.isEditing && !item.answer)
            assertEquals(marker.readText(), item.id.toString())
            check(repo.readQueue(id).single().id == item.id)
            check(repo.getConversationById(id)!!.messageNodes.none { it.selectedId == item.id })
            node(By.text(context.getString(R.string.chat_page_queue_resume))).click()
            withTimeout(15_000) {
                facade.observeCommitted(id).first { chat -> chat.messageNodes.any { it.selectedId == item.id } }
                facade.observeExecution(id).first { it == null }
            }
            check(repo.readQueue(id).isEmpty())
            val confirmed = checkNotNull(repo.getConversationById(id))
            assertEquals(1, confirmed.messageNodes.count { it.selectedId == item.id })
            val scope = me.rerere.rikkahub.data.ai.HistoryActionScopes(confirmed).truncation
            facade.perform(id, me.rerere.rikkahub.service.ConversationAction.Delete(item.id, scope))
            step("pending queue reopened paused then manually committed once without generation")
        }
    }

    private fun verifyHistory(expected: List<String>) {
        val id = File(evidence, "conversation").readText()
        assertEquals(id, context.readStringPreference("lastConversationId"))
        val chat = runBlocking {
            checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(Uuid.parse(id)))
        }
        val messages = run {
            val candidates = chat.messageNodes.map { checkNotNull(it.selectedCandidate) }
            val saved = File(evidence, "opening")
            val opening = candidates.take(8).joinToString { it.id.toString() }
            if (phase == "chat") saved.writeText(opening) else assertEquals(saved.readText(), opening)
            assertEquals(8, candidates.take(8).distinctBy { it.id }.size)
            for ((index, candidate) in candidates.take(12).withIndex()) {
                if (index % 2 == 0) {
                    assertEquals(InputOrigin.User, (candidate.originals.single() as HistoryInput).origin)
                    continue
                }
                assertEquals(id, candidate.execution?.conversationId.toString())
                assertEquals(candidates[index - 1].id, candidate.questionId)
                val responses = candidate.originals.filterIsInstance<ModelResponse>()
                val end = checkNotNull(candidate.settlement)
                assertEquals(1, candidate.originals.count { it is ModelAttempt })
                when (index) {
                    3, 9 -> {
                        assertEquals(if (index == 3) "Partial202" else "Broken505", end.interruptedText)
                        check(responses.isEmpty())
                    }
                    11 -> {
                        check(responses.isEmpty() && end.interruptedText == null)
                        assertEquals(502, candidate.originals.filterIsInstance<AttemptFailure>().single().httpStatus)
                    }
                    else -> assertEquals(1, responses.size)
                }
            }
            // A failed attempt without any output is not an assistant utterance.
            chat.currentMessages.take(11)
        }
        assertEquals(expected, messages.map { "${it.role.name.lowercase()}:${it.toText()}" })
        assertEquals(AssistantStopReason.CANCELLED, messages.single { it.toText() == "Partial202" }.stopReason)
        if ("assistant:Broken505" in expected) {
            assertEquals(AssistantStopReason.ERROR, messages.single { it.toText() == "Broken505" }.stopReason)
        }
    }

    private fun supplement() {
        node(By.textContains("Gateway502"))
        verifyHistory(rejected)
        assertEquals(0, requestCount)
        send("Check606")
        node(By.textContains("Reading606"))
        node(By.res("chat_input")).text = "Limit616"
        node(By.res("chat_supplement").enabled(true)).click()
        node(By.textContains("等待下次推理"))
        send("Queue707")
        node(By.text("1. Queue707"))
        step("queue confirmed; release tool call")
        submitted.countDown()
        node(By.textContains("Done707"))
        node(By.res("chat_send_button").enabled(false))
        assertEquals(3, requestCount)
        verifySupplement()
    }

    private fun verifySupplement() {
        node(By.textContains("Done707"))
        verifyHistory(rejected)
        val id = Uuid.parse(checkNotNull(context.readStringPreference("lastConversationId")))
        val chat = runBlocking { checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(id)) }
        assertEquals(16, chat.messageNodes.size)
        val answer = checkNotNull(chat.messageNodes[13].selectedCandidate)
        val adopted = answer.originals.filterIsInstance<ModelResponse>()
        val input = answer.originals.filterIsInstance<HistoryInput>().single()
        assertEquals(InputOrigin.User, input.origin)
        assertEquals("Limit616", (input.parts.single() as me.rerere.ai.ui.UIMessagePart.Text).text)
        assertEquals(2, adopted.size)
        assertEquals(answer.questionId, chat.messageNodes[12].selectedId)
        assertEquals(answer.execution?.conversationId, id)
        val steps = answer.originals.filterIsInstance<ModelStep>()
        assertEquals(steps.map { it.id }, adopted.map { it.stepId })
        assertEquals(listOf(emptyList(), listOf(input.id)), steps.map { it.supplements })
        val call = answer.calls.values.single()
        assertEquals(adopted.first().id, call.responseId)
        assertEquals(LocalResult.Outcome.SUCCESS, call.result?.outcome)
        check(answer.pending.isEmpty())
        val text = chat.messageNodes[13].currentMessage.toText()
        check(text.indexOf("Reading606") < text.indexOf("用户补充") && text.indexOf("Limit616") in 1 until text.indexOf("Answer606"))
        assertEquals(listOf("Check606", text, "Queue707", "Done707"), chat.currentMessages.takeLast(4).map { it.toText() })
        val binding = "$id:${answer.id}:${input.id}:${adopted.last().id}"
        val file = File(evidence, "binding")
        if (phase == "supplement") file.writeText(binding) else assertEquals(file.readText(), binding)
        // Check real rendered content too. A waiting/returned tray cannot satisfy both selectors.
        if (!device.hasObject(By.textContains("Limit616"))) {
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight / 3, x, device.displayHeight * 2 / 3, 20)
        }
        node(By.textContains("用户补充"))
        node(By.textContains("Limit616"))
        check(!device.hasObject(By.textContains(context.getString(R.string.agent_unknown_source)))) {
            "Unexpected Unknown source label near adopted supplement"
        }
        step("originals $binding")
    }

    private fun verifyReopenedFollowUp() {
        val id = Uuid.parse(checkNotNull(context.readStringPreference("lastConversationId")))
        val chat = runBlocking { checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(id)) }
        assertEquals(18, chat.messageNodes.size)
        val answer = checkNotNull(chat.messageNodes[13].selectedCandidate)
        val adopted = answer.originals.filterIsInstance<ModelResponse>()
        val input = answer.originals.filterIsInstance<HistoryInput>().single()
        assertEquals(File(evidence, "binding").readText(), "$id:${answer.id}:${input.id}:${adopted.last().id}")
        check(answer.pending.isEmpty())
        assertEquals(listOf("Follow808", "Reply808"), chat.currentMessages.takeLast(2).map { it.toText() })
        step("followup verified")
    }

    private fun fault(reset: Boolean) {
        // Use real prior history, including the interrupted response on the next cold start.
        node(By.textContains(if (reset) "ReplyLast404" else "Broken505"))
        verifyHistory(if (reset) history else interrupted)
        synchronized(this) { assertEquals(0, requestCount) }
        send(if (reset) "Drop505" else "Gateway502")
        if (reset) {
            node(By.textContains("Broken505"))
            node(By.res("chat_send_button").hasDescendant(By.desc(context.getString(R.string.stop))))
            step("partial visible; release TCP reset")
            partialVisible.countDown()
        }
        val origin = if (reset) R.string.error_origin_network else R.string.error_origin_server
        node(By.text("${context.getString(origin)} · ${context.getString(R.string.error_title_generation)}"))
        snapshot(checkNotNull(phase))
        node(By.res("chat_send_button").enabled(false))
        val card = seenErrors.single()
        checkNotNull(card.terminal)
        val error = card.facts
        if (reset) {
            assertEquals(FailureOrigin.NETWORK, error.origin)
            node(By.textContains("Broken505"))
            node(By.text(context.getString(R.string.agent_draft)))
        } else {
            assertEquals(FailureOrigin.SERVER, error.origin)
            assertEquals(502, error.httpStatus)
            assertEquals("context_length_exceeded", error.serviceCode)
        }
        synchronized(this) { assertEquals(1, requestCount) }
        verifyHistory(if (reset) interrupted else rejected)
    }

    // adb reverse connects the existing loopback endpoint to the runner, not to a device-side mock.
    private fun online() {
        val prompt = "What is 314 plus 271? Reply with just the three digits."
        node(By.textContains("LiveFlash"))
        send(prompt)
        node(By.textContains("585"), 90_000)
        node(By.res("chat_send_button").enabled(false))
        val id = Uuid.parse(checkNotNull(context.readStringPreference("lastConversationId")))
        val history = runBlocking {
            checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(id)).currentMessages
        }
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), history.map { it.role })
        assertEquals(prompt, history.first().toText())
        assertEquals("585", history.last().toText().trim())
        val usage = checkNotNull(history.last().lastRequestUsage()) { "Missing final request usage" }
        step("usage ${usage.promptTokens} ${usage.completionTokens}")
    }

    @Test
    fun smoke() {
        val live = phase == "live"
        assumeTrue(phase in listOf("chat", "restart", "disconnect", "gateway", "reopen", "live") || originals && phase in listOf("supplement", "verify"))
        check(Build.HARDWARE.startsWith("ranchu") && context.packageName == "me.rerere.rikkahub.debug")
        if (phase == "chat" || live) check(evidence.mkdir()) else check(evidence.isDirectory)
        val server = if (live) null else MockOpenAIServer(script = ::reply)
        server?.start()
        val config = Configurator.getInstance()
        val previousIdle = config.waitForIdleTimeout
        try {
            // Animated streaming UI may never go idle. Wait for the specific nodes, not global quiet.
            if (!live) config.setWaitForIdleTimeout(750)
            step("start $phase")
            if (phase == "chat" || live) seed(live)
            if (phase == "disconnect" || phase == "gateway") runBlocking {
                // Disable transport retries only for RST. A 502 must stand on its own with retries enabled.
                GlobalContext.get().get<SettingsStore>().update {
                    it.copy(networkSetting = it.networkSetting.copy(enableAutoRetry = phase != "disconnect"))
                }
            }
            ActivityScenario.launch(RouteActivity::class.java).use {
                // The UI dismisses cards after five seconds. Observe errors before sending input.
                val errors = GlobalContext.get().get<ConversationFacade>().errors
                val observer = CoroutineScope(Dispatchers.Unconfined).launch {
                    errors.collect { seenErrors.addAllAbsent(it) }
                }
                try {
                    when (phase) {
                        "chat" -> {
                            chat()
                            verifyHistory(history)
                            pendingAcrossRestart(true)
                        }
                        "supplement" -> supplement()
                        "verify" -> {
                            verifySupplement()
                            synchronized(this) { assertEquals(0, requestCount) }
                            send("Follow808")
                            node(By.textContains("Reply808"))
                            node(By.res("chat_send_button").enabled(false))
                            synchronized(this) { assertEquals(1, requestCount) }
                            verifyReopenedFollowUp()
                        }
                        "restart", "reopen" -> {
                            node(By.textContains(if (phase == "restart") "ReplyLast404" else "Gateway502"))
                            if (phase == "restart") pendingAcrossRestart(false)
                            verifyHistory(if (phase == "restart") history else rejected)
                            synchronized(this) { assertEquals(0, requestCount) }
                        }
                        "disconnect", "gateway" -> fault(reset = phase == "disconnect")
                        "live" -> online()
                    }
                    if (!live && phase != "disconnect" && phase != "gateway") {
                        check(!device.hasObject(By.desc(context.getString(R.string.chat_page_dismiss_error))))
                        snapshot(checkNotNull(phase))
                        check(seenErrors.isEmpty()) { "Unexpected errors: ${seenErrors.map { it.title }}" }
                    }
                    step("passed $phase")
                } catch (failure: Throwable) {
                    if (!live) runCatching { snapshot("failure") }.onFailure(failure::addSuppressed)
                    throw failure
                } finally {
                    observer.cancel()
                }
            }
        } finally {
            if (!live) config.setWaitForIdleTimeout(previousIdle)
            server?.stop()
        }
    }
}
