package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.ui.executionSourceAt
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.tools.workspaceTextPage
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class HistoryMaterialsTest {
    @get:Rule val root = TemporaryFolder()
    private val state = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))
    private val path = "/workspace/book.txt"
    private val draft = "old draft\n".repeat(400)
    private val write = UIMessagePart.Tool("write", "workspace_write_file", buildJsonObject {
        put("path", path)
        put("text", draft)
    }.toString(), output = listOf(UIMessagePart.Text("""{"success":true}""")), stepIndex = 1)

    private fun read(step: Int, text: String = draft, start: Int = 1) = UIMessagePart.Tool(
        "read-$step", "workspace_read_file", """{"path":"$path","offset":$start}""",
        output = listOf(UIMessagePart.Text(workspaceTextPage(path, text, start, 200))), stepIndex = step,
        materialSource = "book-root", executionScope = "read-only",
    )

    @Test
    fun `large write and duplicate page shrink the compiled step by the measured amount and recall the old draft`() = runTest {
        val read = read(2)
        val reply = UIMessage.assistant("").copy(parts = listOf(write, read, read(3)), committedPartCount = 3)
        val messages = listOf(UIMessage.user("go"), reply)
        val h = ContextHistory(messages, state.copy(policy = state.policy.copy(triggerTokens = 1800)))
        val preview = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, null)
        assertEquals(listOf(1, 0), preview.targets.map { it.partIndex })
        val before = h.active.estimateRequestBytes(null.replayTarget(), AndroidRequestFiles).bytes
        val after = preview.candidate.active.requestHistory().estimateRequestBytes(null.replayTarget(), AndroidRequestFiles).bytes
        assertEquals(before - after, preview.targets.sumOf { it.savedBytes })
        assertEquals(after, preview.candidate.active.estimateRequestBytes(null.replayTarget(), AndroidRequestFiles).bytes)
        assertEquals(before - after, preview.stats.activeBytes - preview.candidate.trimStats(null).activeBytes)
        assertEquals(2, preview.candidate.active.inspectHistoryTrim(null).trimmedCount)
        val params = TextGenerationParams(Model(contextLength = 16000))
        val result = ContextManager(null) { _, _ -> error("unexpected handoff") }.prepare(h, { throw it }) {
            val step = StepRequest(it.render().requestHistory(), params).measure(null)
            step.copy(budget = step.budget.copy(reportedBase = 1800))
        }
        val record = requireNotNull(result.record)
        assertEquals(2, record.trimmed)
        assertEquals(record.after, record.afterTrim)
        assertEquals(preview.estimatedNetTokens, (record.before - record.after).toLong())
        val sent = result.request.messages.last()
        assertTrue(sent.bodyText.contains("success=true"))
        assertTrue(sent.bodyText.contains(historyRef(reply.id, write)))
        assertFalse(sent.bodyText.contains("old draft"))
        val receipt = (sent.getTools().first().output.single() as UIMessagePart.Text).text
        assertTrue(receipt.contains("endLine=200") && receipt.contains(historyRef(reply.id, read)))
        assertEquals(read(3), sent.getTools().last())
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(root.root), Uuid.random()) { h.branch }
        assertTrue(reader.read(historyRef(reply.id, write)).content.contains(write.input))
        assertTrue(reader.read(historyRef(reply.id, read)).content.contains("old draft"))
        assertEquals(messages, h.active)
    }

    @Test
    fun `folding a plain step keeps its reasoning but never credits it or crosses a signed boundary`() = runTest {
        val thought = UIMessagePart.Reasoning("unchanged".repeat(2000))
        val signed = thought.copy(metadata = GoogleThoughtMetadata("signed").toMetadata())
        val provider = ProviderSetting.OpenAI(includeHistoryReasoning = false)
        fun source(vararg parts: UIMessagePart) = ContextHistory(listOf(
            UIMessage.assistant("").copy(parts = parts.toList()), UIMessage.user("next"),
        ), state)
        val plain = source(thought, write, read(2))
        val trimmed = plain.manualTrim(provider, 0, meter = AppRequestMeter)
        val sent = trimmed.active.requestHistory().first()
        assertEquals(thought, sent.parts.first())
        assertTrue(sent.bodyText.contains(historyRef(sent.id, write)))
        assertEquals(source(write, read(2)).trimPreview(provider, meter = AppRequestMeter).steps.single().savedTokens,
            plain.trimPreview(provider, meter = AppRequestMeter).steps.single().savedTokens)
        assertTrue(source(signed, write, read(2)).trimPreview(provider, meter = AppRequestMeter).steps.isEmpty())
        assertTrue(source(write, signed, read(2)).trimPreview(provider, meter = AppRequestMeter).steps.isEmpty())
    }

    @Test fun `a write needs a successful same-origin change and a read in the open phase`() {
        val old = read(1)
        fun compare(before: UIMessagePart.Tool, after: UIMessagePart.Tool, closed: Boolean = false): Boolean {
            val reply = UIMessage.assistant("").copy(parts = listOf(before, after))
            val h = ContextHistory(listOf(UIMessage.user("对比新旧稿"), reply), state)
            val history = if (!closed) h else h.copy(state = state.copy(work = listOf(WorkChange(
                h.ids, 2, checkNotNull(h.workSources.version(2)), WorkPatch(endPhase = true),
            ))))
            return UseSignal.COMPARISON in history.facts.fact(history.units(reply.id).first()).signals
        }
        val changed = write.copy(stepIndex = 2, materialSource = old.materialSource, executionScope = "write-only",
            output = listOf(UIMessagePart.Text("""{"path":"$path","sizeBytes":100}""")))
        assertTrue(compare(old, changed))
        assertFalse(compare(old, changed, closed = true))
        assertFalse(compare(old, changed.copy(materialSource = "other")))
        assertFalse(compare(old, changed.copy(outcomeUnknown = true)))
        val legacy = old.copy(materialSource = null)
        assertFalse(compare(legacy, changed.copy(materialSource = null, executionScope = legacy.executionScope)))
        assertFalse(compare(legacy, changed))
        val more = read(2, "next\n".repeat(400)).copy(materialSource = null)
        assertTrue(compare(legacy, more))
        assertFalse(compare(legacy.copy(executionScope = null), more.copy(executionScope = null)))
        for (result in listOf(
            """{"path":"$path","sizeBytes":100,"error":"write failed"}""",
            """{"path":"$path","success":false,"sizeBytes":100}""",
            """{"path":"$path","status":"failed","sizeBytes":100}""",
            """{"path":"relative","success":true}""",
            """{"path":"$path","sizeBytes":null}""",
            """{"path":"$path","success":true,"status":"no_change","replacements":0}""",
            """{"path":"/workspace/other.txt","success":true}""",
        )) {
            assertFalse(result, compare(old, changed.copy(output = listOf(UIMessagePart.Text(result)))))
        }
    }

    @Test
    fun `only matching observed pages supersede earlier reads and a comparison retains distinct versions`() = runTest {
        val edit = write.copy(toolName = "workspace_edit_file", stepIndex = 6, materialSource = "book-root", executionScope = "edit-only")
        val reply = UIMessage.assistant("").copy(parts = listOf(
            read(1), read(2), read(3, start = 201), read(4).copy(materialSource = "other-root"),
            read(5, "revised\n".repeat(400)), edit,
            read(7).copy(output = listOf(UIMessagePart.Text("""{"error":"not found"}"""))),
        ))
        fun source(task: String) = ContextHistory(listOf(UIMessage.user("first"), reply, UIMessage.user(task)), state)
        val h = source("continue")
        val plan = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, null)
        assertEquals(listOf(MaterialUse.DUPLICATE, MaterialUse.SUPERSEDED, MaterialUse.ORDINARY,
            MaterialUse.ORDINARY, MaterialUse.ORDINARY, MaterialUse.ORDINARY, MaterialUse.ORDINARY),
            h.units(reply.id).map(plan.window::material))
        val comparing = source("通读并对比新旧稿")
        val old = comparing.units(reply.id)[1]
        val expected = comparing.facts.fact(old)
        assertTrue(expected.signals.containsAll(setOf(UseSignal.COMPARISON, UseSignal.FULL_READ, UseSignal.SUPERSEDED)))
        assertTrue(UseSignal.FULL_READ in comparing.facts.fact(comparing.units(reply.id)[2]).signals)
        assertTrue(comparing.facts.fact(comparing.units(reply.id)[4]).signals.containsAll(setOf(UseSignal.COMPARISON, UseSignal.FULL_READ)))
        assertTrue(UseSignal.COMPARISON in comparing.facts.fact(comparing.units(reply.id)[5]).signals)
        val otherScope = comparing.facts.fact(comparing.units(reply.id)[3])
        assertFalse(UseSignal.COMPARISON in otherScope.signals || UseSignal.FULL_READ in otherScope.signals)
        assertEquals(MaterialUse.ORDINARY, InformationPolicy.AGENT.assess(otherScope.signals))
        val small = ProtectionWindow(comparing, RequestBudget(200, 300, 0, Long.MAX_VALUE))
        val large = ProtectionWindow(comparing, RequestBudget(200, 300000, 0, Long.MAX_VALUE, trend = InputTrend(cacheRead = 10000)))
        assertEquals(expected, small.fact(old))
        assertEquals(expected, large.fact(old))
        val comparison = comparing.manualTrim(null, 0)
        assertEquals(setOf(0, 3), comparison.state.trimmed.map { it.partIndex }.toSet())
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(root.root), Uuid.random()) { comparison.modelBranch }
        assertTrue(reader.read(historyRef(reply.id, reply.parts[3] as UIMessagePart.Tool)).content.contains("old draft"))
        val excluded = ContextHistory(h.original, state.copy(excludedMessages = setOf(reply.id)))
        assertTrue(excluded.facts.signals(emptySet()).isEmpty())
    }

    @Test
    fun `reading and comparison hints respect explicit targets parallel groups scopes negation processed marks and phase end`() = runTest {
        fun fileRead(
            id: String, step: Int, file: String, body: String, scope: String? = "ws-main",
        ) = UIMessagePart.Tool(
            id, "workspace_read_file", """{"path":"$file","offset":1}""",
            output = listOf(UIMessagePart.Text(workspaceTextPage(file, body, 1, 200))),
            stepIndex = step, executionScope = scope,
        )
        val mod1 = fileRead("m1", 1, "/workspace/src/module1.kt", "m1-evidence\n".repeat(300))
        val sibling = fileRead("sib", 1, "/workspace/src/sibling.kt", "sibling-evidence\n".repeat(300))
        val mod2 = fileRead("m2", 2, "/workspace/src/module2.kt", "m2-evidence\n".repeat(300))
        val mod3 = fileRead("m3", 3, "/workspace/src/module3.kt", "m3-evidence\n".repeat(300))
        val otherBook = fileRead("b-old", 4, "/workspace/book.txt", "other-book\n".repeat(300), scope = "ws-other")
        val mainBookOld = fileRead("b-v1", 5, "/workspace/book.txt", "main-v1\n".repeat(300), scope = "ws-main")
        val mainBookNew = fileRead("b-v2", 6, "/workspace/book.txt", "main-v2\n".repeat(300), scope = "ws-main")
        val tail = fileRead("tail", 7, "/workspace/src/tail.kt", "tail\n".repeat(50))
        val reply = UIMessage.assistant("").copy(
            parts = listOf(mod1, sibling, mod2, mod3, otherBook, mainBookOld, mainBookNew, tail),
            committedPartCount = 8,
        )
        val user = UIMessage.user("对比模块 1 和 2，不要对比模块 3，再检查其余文件")
        val h = ContextHistory(listOf(user, reply), state)
        val plan = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, null)
        assertTrue(UseSignal.COMPARISON in h.facts.fact(h.units(reply.id)[0]).signals)
        assertTrue(UseSignal.COMPARISON in h.facts.fact(h.units(reply.id)[2]).signals)
        assertFalse(UseSignal.COMPARISON in h.facts.fact(h.units(reply.id)[3]).signals)
        assertEquals(MaterialUse.ACTIVE, plan.window.material(h.units(reply.id)[0]))
        assertEquals(MaterialUse.ORDINARY, plan.window.material(h.units(reply.id)[1]))
        assertEquals(MaterialUse.ORDINARY, plan.window.material(h.units(reply.id)[3]))
        // Parallel sibling of module1 stays protected as one group; independent unrelated batches trim cleanly.
        val trimmed = h.manualTrim(null, 0)
        assertEquals(setOf(3, 4, 5, 6), trimmed.state.trimmed.map { it.partIndex }.toSet())
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(root.root), Uuid.random()) { trimmed.modelBranch }
        assertTrue(reader.read(historyRef(reply.id, mod3)).content.contains("m3-evidence"))

        // A unique version pair disambiguates the same path across different material sources.
        val byFile = ContextHistory(listOf(UIMessage.user("对比 book.txt"), reply), state)
        assertFalse(UseSignal.COMPARISON in byFile.facts.fact(byFile.units(reply.id)[4]).signals)
        assertTrue(UseSignal.COMPARISON in byFile.facts.fact(byFile.units(reply.id)[5]).signals)
        assertTrue(UseSignal.COMPARISON in byFile.facts.fact(byFile.units(reply.id)[6]).signals)
        assertEquals(setOf(0, 1, 2, 3, 4), byFile.manualTrim(null, 0).state.trimmed.map { it.partIndex }.toSet())

        // Processed marks help unrelated files exit without overriding active comparison evidence.
        val markRefs = listOf(historyRef(reply.id, mod1), historyRef(reply.id, mod3))
        val marked = h.copy(state = h.state.copy(work = listOf(
            me.rerere.rikkahub.data.model.WorkChange(
                h.ids, reply.parts.size, checkNotNull(h.workSources.version(reply.parts.size)),
                me.rerere.rikkahub.data.model.WorkPatch(processed = markRefs),
            ),
        )))
        val markedWindow = ProtectionWindow(marked, RequestBudget(500, 2000, 0, Long.MAX_VALUE))
        assertEquals(MaterialUse.ACTIVE, markedWindow.material(marked.units(reply.id)[0]))
        assertEquals(MaterialUse.PROCESSED, markedWindow.material(marked.units(reply.id)[3]))

        // Ending the phase releases old comparison locks; a later read or fresh comparison re-evaluates cleanly.
        val closed = h.copy(state = h.state.copy(work = listOf(
            me.rerere.rikkahub.data.model.WorkChange(
                h.ids, reply.parts.size, checkNotNull(h.workSources.version(reply.parts.size)),
                me.rerere.rikkahub.data.model.WorkPatch(endPhase = true),
            ),
        )))
        assertFalse(UseSignal.COMPARISON in closed.facts.fact(closed.units(reply.id)[0]).signals)
        assertEquals(setOf(0, 1, 2, 3, 4, 5, 6), closed.manualTrim(null, 0).state.trimmed.map { it.partIndex }.toSet())
        val switched = ContextHistory(listOf(user, reply, UIMessage.user("比较两个方案的费用")), state)
        assertFalse(UseSignal.COMPARISON in switched.facts.fact(switched.units(reply.id)[0]).signals)
        assertFalse(UseSignal.COMPARISON in switched.facts.fact(switched.units(reply.id)[2]).signals)
        // Re-accessing a closed file via conversation_history protects the present original without re-locking unrelated ones.
        val recallRef = historyRef(reply.id, mod1)
        val recall = UIMessagePart.Tool(
            "rec", "conversation_history", """{"action":"read","ref":"$recallRef"}""",
            output = listOf(UIMessagePart.Text("""{"action":"read","ref":"$recallRef","content":"m1-evidence"}""")),
            stepIndex = 8, executionScope = "ws-main", finishedAt = kotlin.time.Clock.System.now(),
        )
        val reopened = ContextHistory(listOf(user, reply, UIMessage.user("复核旧证据"),
            UIMessage.assistant("").copy(parts = listOf(recall), committedPartCount = 1)), closed.state)
        val reopenedTrimmed = reopened.manualTrim(null, 0).state.trimmed.map { it.partIndex }.toSet()
        assertFalse(0 in reopenedTrimmed)
        assertTrue(setOf(2, 3, 4).all { it in reopenedTrimmed })
    }

    @Test
    fun `plain parallel batch folds atomically beside a signed step and partial restore replays both calls`() = runTest {
        val signed = write.copy(metadata = GoogleThoughtMetadata("sealed").toMetadata())
        val failure = write.copy(toolCallId = "failure", stepIndex = 2, output = listOf(UIMessagePart.Text("""{"error":"full"}""")))
        val tiny = write.copy(toolCallId = "tiny", stepIndex = 2, input = "{}", output = listOf(UIMessagePart.Text("ok")))
        val a = ProviderSetting.Google().executionSource(Model(modelId = "a"))
        val b = ProviderSetting.Claude().executionSource(Model(modelId = "b"))
        val reply = UIMessage.assistant("").copy(
            parts = listOf(UIMessagePart.Reasoning("reason"), signed, failure, tiny, read(3)),
            executionSegments = listOf(ExecutionSegment(0, 4, a), ExecutionSegment(4, 5, b)),
        )
        val h = ContextHistory(listOf(reply, UIMessage.user("next")), state)
        val trimmed = h.manualTrim(null, 0)
        assertEquals(setOf(2, 3), trimmed.state.trimmed.map { it.partIndex }.toSet())
        assertTrue(trimmed.state.trimmed.all { it.foldCall })
        val sent = trimmed.active.requestHistory().first()
        val folded = trimmed.facts.fact(trimmed.units(reply.id)[2])
        assertTrue(folded.previous?.manual == true)
        assertEquals(Presentation.SHORT_RECORD, folded.presentation)
        assertFalse(folded.carriesArguments)
        assertEquals(listOf(signed, read(3)), sent.getTools())
        assertEquals(a, sent.executionSourceAt(1))
        assertEquals(null, sent.executionSourceAt(2)) // synthetic receipt, not assistant output
        assertEquals(b, sent.executionSourceAt(3))
        assertEquals(4, sent.executionSegmentAt(3)?.originalIndex(3))
        val slice = checkNotNull(h.project(reply) { it.index == 4 })
        assertEquals(b, slice.executionSourceAt(0))
        assertEquals(4, slice.executionSegmentAt(0)?.originalIndex(0))
        assertEquals(reply.parts.first(), sent.parts.first())
        assertEquals(4, sent.parts.size)
        assertTrue(sent.bodyText.contains("error=full") && sent.bodyText.contains("status=unknown"))
        assertTrue(sent.bodyText.contains(historyRef(reply.id, failure)) && sent.bodyText.contains(historyRef(reply.id, tiny)))
        val restored = ContextHistory(h.original, trimmed.state.restore(reply.id, "tiny"))
        assertEquals(reply, restored.active.requestHistory().first())
        val pinned = ContextHistory(h.original, trimmed.state.copy(pins = setOf(ContextSource(reply.id, 3, tiny.version()))))
        assertEquals(reply, pinned.active.requestHistory().first())
        val changed = reply.copy(parts = reply.parts.toMutableList().apply { set(3, tiny.copy(input = "{\"x\":1}")) })
        assertEquals(changed, ContextHistory(listOf(changed, h.original.last()), trimmed.state).active.requestHistory().first())
    }

    @Test
    fun `only explicit omission selects recoverable visible attachments at canonical coordinates`() = runTest {
        val image = UIMessagePart.Image("data:image/png;base64," + "A".repeat(2048))
        val remote = image.copy(url = "https://example.invalid/photo")
        val old = UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("look"), image, remote))
        val current = UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("now"), image))
        val tool = write.copy(output = listOf(image))
        val messages = listOf(old, UIMessage.assistant("").copy(parts = listOf(tool)), current)
        val h = ContextHistory(messages, state)
        assertTrue(h.manualTrim(null, 0).state.trimmed.isEmpty())
        val handoff = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null)
        assertEquals(MaterialUse.ACTIVE, handoff.window.material(h.units(old.id)[1]))
        assertFalse(handoff.handoff?.slices.orEmpty().any { it.messageId == old.id && 1 in it.parts })
        val plan = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY,
            ProviderSetting.OpenAI(), keep = 1, attachmentsOnly = true, meter = AppRequestMeter)
        assertFalse(plan.requiresModel)
        assertTrue(plan.selection.local.changes.single().from.recoverable)
        val target = plan.attachments.single()
        assertEquals(old.id, target.messageId)
        assertEquals(1, target.partIndex)
        val omitted = old.omitAttachments(plan.attachments)
        assertTrue(omitted.parts[1].isOmitted())
        assertEquals(remote, omitted.parts[2])
        assertFalse(listOf(omitted).requestHistory().single().bodyText.contains("AAAA"))
        val pinned = ContextHistory(messages, state.copy(pins = setOf(old.bodySource())))
        assertTrue(pinned.planMaintenance(MaintenanceOrigin.DEBUG, MaintenanceIntent.TRIM_ONLY,
            null, keep = 1, attachmentsOnly = true).attachments.isEmpty())
        assertEquals(messages, h.active)
    }

    @Test fun `manual and automatic upgrades price only what native or text evidence still carries`() = runTest {
        val base = ContextBaselineWorkloads.c031ParallelLargeScriptPair().run { originalWorkload(original, state) }
        val id = base.branch[1].id
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        for (target in listOf(model, model.copy(abilities = emptyList()))) {
            val params = TextGenerationParams(target)
            suspend fun ContextHistory.command(index: Int) = applyCommand(
                ContextCommand(id, statusFor(id)!!.version, ContextAction.TRIM, index), provider, params, AppRequestMeter)
            suspend fun ContextHistory.measured() = StepRequest(ContextProjection(this).render().requestHistory(), params)
                .measure(provider, meter = AppRequestMeter)
            val one = base.command(0)
            val referenced = one.command(1)
            assertTrue(referenced.state.trimmed.none { it.foldCall })
            assertFalse(referenced.statusFor(id)!!.allows(ContextAction.TRIM, 0))
            assertTrue(referenced.statusFor(id)!!.allows(ContextAction.TRIM))
            val before = referenced.measured()
            val request = ContextBaselineWorkloads.captureWireBody(provider, before.step)
            assertTrue("script-a-source" in request && "script-b-source" in request)
            assertEquals(target == model, "function_call" in request)
            val after = referenced.command(-1).measured()
            val offered = referenced.trimCandidates(referenced.trimStats(provider, params = params, meter = AppRequestMeter))
            assertEquals(2, offered.size)
            assertEquals(before.budget.bodyBytes - after.budget.bodyBytes, offered.sumOf { it.savedBytes })
            assertEquals((before.budget.inputTokens - after.budget.inputTokens).toLong(), offered.sumOf { it.savedTokens })
            val limited = referenced.copy(state = referenced.state.copy(policy = referenced.state.policy.copy(
                enabled = true, strictInputTokens = 1000)))
            val result = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("not paid") }
                .prepare(limited, { throw it }) {
                    StepRequest(it.render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
                }
            assertEquals(after.budget.inputTokens, result.budget.inputTokens)
            assertEquals(2, result.record!!.trimmed)
            val wire = ContextBaselineWorkloads.captureWireBody(provider, result.request)
            assertFalse("script-a-source" in wire || "script-b-source" in wire || "out-a" in wire || "out-b" in wire)
            assertTrue("script_a.sh" in wire && "script_b.sh" in wire && "exitCode=0" in wire)
            assertTrue(result.state.trimmed.all { it.foldCall && !it.manual && it.resultChoice?.manual == true })
            assertEquals(referenced.state.trimmed, result.state.trimmed.mapNotNull { it.undoFold() }.toSet())
            val selected = limited.copy(state = result.state)
            val restored = selected.restoreActive(ProtectionWindow(selected, result.budget,
                information = InformationPolicy { MaterialUse.ACTIVE }), 100000, WorkloadPolicy)
            assertEquals(referenced.state.trimmed, restored.state.trimmed)
        }
    }

    @Test fun `manual max after restoring one parallel call survives automatic active evidence recovery`() = runTest {
        val base = ContextBaselineWorkloads.c031ParallelLargeScriptPair().run { originalWorkload(original, state) }
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val model = ContextBaselineWorkloads.defaultModel()
        val params = TextGenerationParams(model, sessionId = ContextBaselineWorkloads.fixedUuid(410).toString())
        suspend fun ContextHistory.prepare(limit: Int?): PreparedContext {
            val scope = copy(state = state.copy(policy = state.policy.copy(enabled = true, strictInputTokens = limit)))
            val manager = ContextManager(provider, meter = AppRequestMeter, information = InformationPolicy { MaterialUse.ACTIVE }) {
                _, _ -> error("no handoff")
            }
            return manager.prepare(scope, { throw it }) {
                StepRequest(it.render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            }
        }
        val auto = base.prepare(1000)
        assertEquals(2, auto.state.trimmed.count { it.foldCall && !it.manual })
        val selected = base.copy(state = auto.state)
        // Prove this very same next preparation would restore automatic choices.
        assertTrue(selected.prepare(null).state.trimmed.isEmpty())
        val id = base.branch[1].id
        val partial = selected.applyCommand(ContextCommand(id, selected.statusFor(id)!!.version, ContextAction.RESTORE, 0), null)
        val max = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
        val plan = partial.planMaintenance(MaintenanceOrigin.USER, max.intent, provider, model = model,
            options = max, params = params, meter = AppRequestMeter)
        assertEquals(2, plan.targets.size)
        val manual = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no handoff") }
            .applyManual(plan, System.nanoTime())
        val saved = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(manual.state))
        val next = manual.copy(state = saved).prepare(null)
        val wire = ContextBaselineWorkloads.captureWireBody(provider, next.request)
        assertEquals(ContextBaselineWorkloads.captureWireBody(provider, auto.request), wire)
        assertEquals(auto.budget.localTokens, next.budget.localTokens)
        assertEquals(2, next.state.trimmed.count { it.manual && it.owner == null && it.foldCall })
    }

    @Test fun `summary rollback reveals earlier manual result and no unrequested sibling`() = runTest {
        val base = ContextBaselineWorkloads.c031ParallelLargeScriptPair().run { originalWorkload(original, state) }
        val row = base.branch[1]
        // A response can have a body before its parallel declarations.
        val parts = listOf(UIMessagePart.Text("historical report")) + row.parts
        val site = checkNotNull(row.originalSite)
        val report = row.copy(parts = parts, committedPartCount = parts.size,
            executionSegments = row.executionSegments.map { it.copy(endExclusive = parts.size) },
            originalSite = site.copy(receipts = site.receipts.mapKeys { it.key + 1 },
                successfulCalls = site.successfulCalls.mapTo(mutableSetOf()) { it + 1 }))
        val full = base.copy(original = base.original.map { if (it.id == row.id) report else it })
        suspend fun ContextHistory.action(action: ContextAction, index: Int = -1) = applyCommand(
            ContextCommand(row.id, statusFor(row.id)!!.version, action, index, text = "brief", trimTools = true), null)
        val single = full.action(ContextAction.TRIM, 1)
        val combined = single.action(ContextAction.SUMMARY)
        assertEquals(2, combined.state.trimmed.count { it.foldCall && it.owner != null })
        val saved = combined.copy(state = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(combined.state)))
        val rolledBack = saved.action(ContextAction.RESTORE)
        assertEquals(single.state.trimmed, rolledBack.state.trimmed)
        val tools = rolledBack.active.requestHistory()[1].getTools()
        assertFalse("out-a" in tools.first().output.toString())
        assertTrue("out-b" in tools.last().output.toString())

        // A later independent whole-group trim must instead survive deleting the summary.
        val independent = saved.action(ContextAction.RESTORE, 1).action(ContextAction.TRIM).action(ContextAction.RESTORE)
        val provider = ContextBaselineWorkloads.defaultResponsesProvider()
        val params = TextGenerationParams(ContextBaselineWorkloads.defaultModel())
        suspend fun ContextHistory.wire() = ContextBaselineWorkloads.captureWireBody(provider,
            StepRequest(ContextProjection(this).render().requestHistory(), params))
        assertEquals(full.action(ContextAction.TRIM).wire(), independent.wire())
        assertEquals(2, independent.state.trimmed.count { it.manual && it.owner == null && it.foldCall })
    }

    @Test fun `an opaque boundary only falls back to paired references and a partial restore never restores its sibling`() = runTest {
        val sample = ContextBaselineWorkloads.c031ParallelLargeScriptPair()
        val base = originalWorkload(sample.original, sample.state)
        val row = base.branch[1]
        val signed = GoogleThoughtMetadata("sealed-part").toMetadata()
        val folded = base.manualTrim(null, 0)
        val next = folded.branch.last()
        val tool = next.getTools().single().copy(metadata = signed)
        val guarded = folded.copy(original = folded.original.dropLast(1) + next.copy(parts = listOf(tool)))
        val pair = guarded.active.requestHistory()[1].getTools()
        assertEquals(2, pair.size)
        assertTrue(pair.all { "script-" in it.input && "ref=t:" in it.output.toString() })
        assertTrue(guarded.units(row.id).all { guarded.facts.fact(it).presentation == Presentation.RESULT_REFERENCE })
        assertTrue(guarded.state.trimmed.all { it.foldCall })
        assertTrue(guarded.active.requestHistory().last().getTools().single().metadata == signed)
        assertTrue(folded.active.requestHistory()[1].getTools().isEmpty())
        val restricted = guarded.copy(state = guarded.state.copy(policy = guarded.state.policy.copy(strictInputTokens = 900)))
        val error = runCatching {
            ContextManager(null) { _, _ -> error("no summary") }.prepare(restricted, { throw it }) {
                StepRequest(it.render().requestHistory(), TextGenerationParams(Model(contextLength = 16000))).measure(null)
            }
        }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (error as? ContextStateException)?.errorCode)
        val partial = folded.applyCommand(ContextCommand(row.id, folded.statusFor(row.id)!!.version, ContextAction.RESTORE, 0), null)
        val outbound = partial.active.requestHistory()[1].getTools()
        assertTrue("out-a" in outbound.first().output.toString())
        assertTrue("out-b" !in outbound.last().output.toString() && "ref=t:" in outbound.last().output.toString())
        assertEquals(folded.active.requestHistory(), partial.manualTrim(null, 0).active.requestHistory())
    }
}
