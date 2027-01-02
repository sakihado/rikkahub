package me.rerere.rikkahub.data.ai.context

import java.io.File
import java.net.URI
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.RequestFiles
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.displayUsage
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.replayParams
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.manualPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RequestPreparationTest {
    @get:Rule val root = TemporaryFolder()
    private val model = ContextBaselineWorkloads.defaultModel().copy(inputModalities = listOf(Modality.TEXT))
    private val provider = ContextBaselineWorkloads.defaultResponsesProvider().copy(models = listOf(model))
    private val role = Assistant(name = "Fixture", chatModelId = model.id)
    private val settings = Settings(assistantId = role.id, assistants = listOf(role), chatModelId = model.id,
        providers = listOf(provider))

    @Test
    fun `idle estimates use the bound target and injected meter without attachment conversions`() = runTest {
        val image = UIMessagePart.Image("file:///local/idle.png")
        val first = UIMessage.user("first").copy(parts = listOf(image, UIMessagePart.Text("first")))
        val messages = listOf(first, UIMessage.assistant("done"), UIMessage.user("next"))
        val chat = Conversation(assistantId = role.id, messageNodes = messages.map { it.toMessageNode() }).bindConfig(settings)
        val target = checkNotNull(settings.localTarget(chat))
        var calls = 0
        val files = object : RequestFiles {
            override fun length(url: String): Long = error("no extraction")
            override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long {
                assertFalse(exact)
                return 4096
            }
        }
        val base = RequestMeter.create({ route, params -> route.replayTarget(params) }, files)
        val meter = object : RequestMeter by base {
            override fun historyTokens(renderedHistory: List<UIMessage>, provider: ProviderSetting?, params: TextGenerationParams?): Int {
                assertEquals(target.setting, provider)
                assertEquals(target.replayParams(chat), params)
                calls++
                return 8123
            }
        }
        val (_, preview) = chat.manualPlan(target, MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY,
            scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX, includeAttachments = true),
            MaintenanceOrigin.USER, meter = meter)
        assertFalse(preview.requiresModel)
        assertEquals(8123, preview.before)
        val beforeDisplay = calls
        assertTrue(beforeDisplay > 0)
        assertEquals(8123, chat.displayUsage(settings, null, meter).estimatedNext)
        assertEquals(beforeDisplay + 1, calls)
    }

    @Test
    fun `manual attachment selection follows injected recoverability not the physical file or its size`() = runTest {
        val file = File(root.root, "local.png")
        val uri = file.toPath().toUri().toString()
        val image = UIMessagePart.Image(uri)
        val first = UIMessage.user("first").copy(parts = listOf(UIMessagePart.Text("look"), image))
        val messages = listOf(first, UIMessage.assistant("done"), UIMessage.user("next"))
        val chat = Conversation(assistantId = role.id, messageNodes = messages.map { it.toMessageNode() }).bindConfig(settings)
        val target = checkNotNull(settings.localTarget(chat))
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, includeAttachments = true)
        var regular: Boolean? = true
        val files = object : RequestFiles {
            override fun length(url: String) = 0L
            override fun mediaRevision(url: String) = "unchanged"
            override fun isRegularFile(url: String): Boolean? {
                assertEquals(uri, url)
                return regular
            }
            override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean) = 8000L
        }
        val meter = RequestMeter.create({ route, params -> route.replayTarget(params) }, files)
        suspend fun preview(selection: MaintenanceOptions = options): MaintenancePreview {
            val (plan, preview) = chat.manualPlan(target, selection, MaintenanceOrigin.USER, meter = meter)
            assertEquals(plan.attachments.size, preview.attachments)
            assertEquals(preview.attachments == 1, plan.candidate.branch.first().parts[1].isOmitted())
            if (preview.attachments == 1) {
                val item = plan.attachments.single()
                assertEquals(first.id, item.messageId)
                assertEquals(1, item.partIndex)
                assertEquals(8000L, item.bytes)
            }
            return preview
        }
        val absent = preview()
        file.writeText("physical contents are not authoritative")
        val present = preview()
        regular = false
        assertEquals(0, preview().attachments)
        regular = null
        assertEquals(0, preview().attachments)
        regular = true
        assertTrue(file.delete())
        val removed = preview()
        assertEquals(listOf(1, 1, 1), listOf(absent, present, removed).map { it.attachments })
        assertEquals(absent.version, present.version)
        assertEquals(absent.version, removed.version)
        assertEquals(0, preview(options.copy(protect = listOf(first.id))).attachments)
        assertEquals(0, preview(options.copy(includeAttachments = false)).attachments)
        assertFalse(image.isOmitted())
    }

    @Test
    fun `host facts allow an empty regular file but not a missing original or directory`() = runTest {
        val file = root.newFile("empty.txt")
        val originals = listOf(file, File(root.root, "missing.txt"), root.newFolder("directory"))
        val first = UIMessage.user("first").copy(parts = originals.map {
            UIMessagePart.Document(it.toPath().toUri().toString(), it.name)
        })
        val messages = listOf(first, UIMessage.assistant("done"), UIMessage.user("next"))
        val chat = Conversation(assistantId = role.id, messageNodes = messages.map { it.toMessageNode() }).bindConfig(settings)
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, includeAttachments = true)
        val (plan, preview) = chat.manualPlan(checkNotNull(settings.localTarget(chat)), options, MaintenanceOrigin.USER, meter = AppRequestMeter)
        assertEquals(1, preview.attachments)
        assertEquals(0, plan.attachments.single().partIndex)
        assertEquals(0L, plan.attachments.single().bytes)
        assertEquals(listOf(true, false, false), plan.candidate.branch.first().parts.map { it.isOmitted() })
    }

    @Test
    fun `a changed local image invalidates converted input but alternatives never repeat OCR`() = runTest {
        val file = root.newFile("input.png").apply { writeText("first image contents") }
        val image = UIMessagePart.Image(file.toURI().toString())
        val original = UIMessage.user("inspect").copy(parts = listOf(image, UIMessagePart.Text("inspect")))
        val history = ContextHistory(listOf(original), me.rerere.rikkahub.data.model.ConversationContext())
        var conversions = 0
        val compiler = PromptCompiler("", null, null, TurnAttachments(
            ProviderCapabilities.resolve(provider, model), { _, _, _, _ -> error("no books") },
            { conversions++; File(URI(it.url)).readText() },
            mediaRevision = AppRequestMeter.files::mediaRevision,
        ))
        val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no summary") }
        val params = TextGenerationParams(model, sessionId = "media-revision")
        suspend fun prepare(): Pair<String, RequestBudget> {
            val project = compiler.preparation(provider, params, null, AppRequestMeter)
            val candidate = project(ContextProjection(history))
            val selected = manager.prepare(history, { throw it }, project = project)
            assertEquals(candidate.step, selected.request)
            return ContextBaselineWorkloads.captureWireBody(provider, selected.request) to selected.budget
        }
        val (before, first) = prepare()
        assertTrue("first image contents" in before)
        assertEquals(1, conversions)
        assertEquals(before, prepare().first)
        assertEquals(1, conversions)
        file.writeText("replacement image contents".repeat(100))
        val (after, second) = prepare()
        assertEquals(2, conversions)
        assertTrue("replacement image contents" in after && "first image contents" !in after)
        assertNotEquals(first.prefix, second.prefix)
        assertTrue(second.inputTokens > first.inputTokens && second.bodyBytes > first.bodyBytes)
    }
}
