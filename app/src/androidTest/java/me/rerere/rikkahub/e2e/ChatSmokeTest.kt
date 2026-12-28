package me.rerere.rikkahub.e2e

import android.os.Build
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.baselineprofile.MockOpenAIServer
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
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
    private val expected = listOf("First101", "Hold202", "Edited303", "Last404")
    private val original = "Draft303"
    private val disconnected = CountDownLatch(1)
    private val requests = mutableListOf<String>()

    private fun step(name: String) {
        Log.i("ChatSmoke", name)
        File(evidence, "steps.txt").appendText("$name\n")
    }

    private fun snapshot(name: String) {
        check(device.takeScreenshot(File(evidence, "$name.png")))
        device.dumpWindowHierarchy(File(evidence, "$name.xml"))
    }

    private fun node(selector: BySelector, timeout: Long = 20_000) = checkNotNull(device.wait(Until.findObject(selector), timeout)) {
        "Missing UI: $selector"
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

    // Keep only synthetic user markers. Never export headers, system prompts or raw request bodies.
    @Synchronized
    private fun reply(request: JSONObject): MockOpenAIServer.Stream {
        val messages = request.getJSONArray("messages")
        val users = (0 until messages.length()).map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "user" }.map { message ->
                val content = message.get("content")
                val text = if (content is JSONArray) {
                    (0 until content.length()).joinToString("") { content.getJSONObject(it).optString("text") }
                } else content.toString()
                text.takeIf { it in expected || it == original } ?: "unexpected"
            }
        val last = users.lastOrNull() ?: "missing"
        requests += last
        val valid = request.optBoolean("stream") && request.optString("model") == "mock-model" &&
            users == expected.take(requests.size) && requests.size <= expected.size
        File(evidence, "requests.jsonl").appendText(
            JSONObject().put("users", JSONArray(users)).put("valid", valid).toString() + "\n"
        )
        if (!valid) return MockOpenAIServer.Stream("UnexpectedRequest")
        return when (last) {
            "Hold202" -> MockOpenAIServer.Stream("Partial202") { disconnected.countDown() }
            else -> MockOpenAIServer.Stream("Reply$last")
        }
    }

    private fun seed(live: Boolean = false) = runBlocking {
        val model = if (live) Model(modelId = "deepseek-flash", displayName = "LiveFlash")
            else Model(modelId = "mock-model", displayName = "SmokeModel")
        val provider = ProviderSetting.OpenAI(
            name = if (live) "Live" else "Smoke", apiKey = "mock", models = listOf(model),
            baseUrl = "http://127.0.0.1:${MockOpenAIServer.PORT}/v1",
        )
        GlobalContext.get().get<SettingsStore>().update { settings ->
            settings.copy(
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
        snapshot("paused")
        step("edit")
        val queue = node(By.res("chat_message_queue"))
        queue.findObjects(By.text(context.getString(R.string.edit))).minBy { it.visibleBounds.top }.click()
        node(By.text(original)).text = "Edited303"
        node(By.text("Edited303"))
        node(By.text(context.getString(R.string.chat_page_save))).click()
        node(By.text("1. Edited303"))
        node(By.text("2. Last404"))
        synchronized(this) { assertEquals(expected.take(2), requests) }
        step("resume")
        node(resume).click()
        node(By.textContains("ReplyLast404"))
        node(By.res("chat_send_button").enabled(false))
        check(!device.hasObject(By.res("chat_message_queue")))
        synchronized(this) { assertEquals(expected, requests) }
        File(evidence, "conversation").writeText(checkNotNull(context.readStringPreference("lastConversationId")))
    }

    private fun verifyHistory() {
        node(By.textContains("ReplyLast404"))
        val id = File(evidence, "conversation").readText()
        assertEquals(id, context.readStringPreference("lastConversationId"))
        val messages = runBlocking {
            checkNotNull(GlobalContext.get().get<ConversationRepository>().getConversationById(Uuid.parse(id))).currentMessages
        }
        fun texts(role: MessageRole) = messages.filter { it.role == role }.map { message ->
            message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        }
        assertEquals(expected, texts(MessageRole.USER))
        assertEquals(expected.filterNot { it == "Hold202" }.map { "Reply$it" },
            texts(MessageRole.ASSISTANT).filterNot { it.isBlank() || it == "Partial202" })
        synchronized(this) { check(requests.isEmpty()) { "Unexpected replay after restart" } }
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
        val phase = InstrumentationRegistry.getArguments().getString("smokePhase")
        val live = phase == "live"
        assumeTrue(live || phase == "chat" || phase == "restart")
        check(Build.HARDWARE.startsWith("ranchu") && context.packageName == "me.rerere.rikkahub.debug")
        if (phase == "restart") check(evidence.isDirectory) else check(evidence.mkdir())
        val server = if (live) null else MockOpenAIServer(script = ::reply)
        server?.start()
        try {
            step("start $phase")
            if (phase != "restart") seed(live)
            ActivityScenario.launch(RouteActivity::class.java).use {
                try {
                    when (phase) {
                        "chat" -> chat()
                        "restart" -> verifyHistory()
                        "live" -> online()
                    }
                    if (!live) snapshot("$phase")
                    step("passed $phase")
                } catch (failure: Throwable) {
                    if (!live) runCatching { snapshot("failure") }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }
        } finally {
            server?.stop()
        }
    }
}
