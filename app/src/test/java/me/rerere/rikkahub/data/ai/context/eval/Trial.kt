package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.*
import me.rerere.rikkahub.data.ai.context.*
import me.rerere.rikkahub.data.ai.context.Selection
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.HistoryArchive
import me.rerere.rikkahub.data.ai.tools.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import me.rerere.rikkahub.service.*
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import java.io.File
import java.util.BitSet
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

internal enum class Strategy { OFF, F, C06, EDGE, USE, HOLD, MERGE, PACED }

/** Only inspect offers the installed B/B2 policy actually requested. No shadow choice on live offers. */
internal class TrialPolicy(val strategy: Strategy, window: MainInputWindow, private val firstTarget: Int? = null) : ResourcePolicy by WorkloadPolicy {
    private var firstPending = firstTarget != null
    init { require(firstTarget == null || strategy == Strategy.F) }
    private val supplement = when (strategy) {
        Strategy.PACED, Strategy.OFF, Strategy.C06 -> null
        else -> SupplementPolicy(Arm.valueOf(strategy.name), null, window)
    }
    private val paced by lazy { ScreeningPolicy(Rule.PACED, null) { window.samples } }
    lateinit var history: ContextHistory
    private var decision: Decision? = null

    fun prepared(budget: RequestBudget): Decision {
        if (strategy == Strategy.OFF) return Decision(before = budget.inputTokens)
        if (strategy == Strategy.MERGE) supplement?.previousPrefix = budget.prefix?.let { it.commonTokens(it) }
        return checkNotNull(decision).also { decision = null }
    }

    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
        check(decision == null && strategy != Strategy.OFF && !limits.input.allowHandoff)
        val before = offers.original.budget
        val target = limits.input.trigger
        var groups = -1
        var pool = ""
        fun coordinate(item: MaterialFact) = "${history.position(history.byId.getValue(item.source.messageId))}:${item.source.index}"
        val observed = object : MaintenanceCandidates by offers {
            override suspend fun trims() = offers.trims().also { all ->
                val usable = all.filter { !it.soft && it.savedTokens > 0 }
                groups = usable.size
                pool = usable.joinToString(";") { group ->
                    "${group.priority}:${group.savedTokens}:" + group.changes.joinToString("+") { coordinate(it.from) }
                }
            }
        }
        supplement?.bind(history)
        val proposed = (supplement ?: if (strategy == Strategy.PACED) paced else WorkloadPolicy).choose(limits, observed)
        val fallback = if (strategy == Strategy.PACED) paced.fallback else supplement?.actual?.substringAfter("C:", "")
        val reason = fallback.orEmpty()
        // Only veto a real, discretionary F cut; capacity, recovery and restore fallback always win.
        val delayed = firstPending && reason.isEmpty() && proposed.local.changes.isNotEmpty() &&
            before.inputTokens < checkNotNull(firstTarget) && limits.pressure(before) == "preference" &&
            before.canSendChat && !limits.input.rejected && limits.input.mode == SelectionMode.AUTOMATIC
        val choice = if (delayed) Selection(offers.original) else proposed
        if (choice.local.changes.isNotEmpty()) firstPending = false
        val qualified = reason.isEmpty() && when (strategy) {
            Strategy.F -> before.inputTokens > target && groups > 0
            Strategy.C06 -> limits.pressure(before) != null && groups > 0 || choice.local.changes.isNotEmpty()
            Strategy.PACED -> paced.qualified
            else -> supplement?.qualified == true
        }
        val selected = choice.local.changes.map { (item, to) ->
            // Stable coordinates within this synthetic committed branch, not random original IDs.
            "${coordinate(item)}:$to"
        }.sorted()
        val intent = if (groups == 0) history.facts.signals(history.facts.recent).count { (_, signals) ->
            UseSignal.COMPARISON in signals || UseSignal.FULL_READ in signals
        } else null
        decision = Decision(before.inputTokens, groups, qualified, reason, choice.outcome, selected, pool, intent,
            (choice.deferred ?: choice.reason ?: choice.skipped)?.researchCode()?.name.orEmpty(), delayed)
        return choice
    }
}

internal data class Decision(
    val before: Int = 0, val groups: Int = -1, val qualified: Boolean = false, val fallback: String = "",
    val outcome: SelectionOutcome = SelectionOutcome.UNCHANGED, val selected: List<String> = emptyList(),
    val pool: String = "", val intentSignals: Int? = null, val why: String = "", val delayed: Boolean = false,
)

/** Never log tool inputs, output, failure messages, paths, or arbitrary provider strings. */
internal enum class Phase {
    START, PREPARING, PREPARED, ADOPTED, TURN_DONE, REOPENING, VERIFIED, REPORTED,
    READ_DIRECTORY, READ_MISSING, TOOL_FAILED, TOOL_DENIED, TURN_FAILED,
}

internal class Progress(private val file: File, private val ordinal: Int) {
    fun record(phase: Phase, exit: TrialExit, strategy: Strategy, desk: Desk) {
        val row = buildJsonObject {
            put("trial", ordinal); put("turn", exit.round); put("phase", phase.name)
            put("attempts", exit.funds.attempts); put("responses", exit.steps.size)
            put("lastOp", exit.steps.lastOrNull()?.operation)
            if (exit.profile != Profile.LEGACY && phase == Phase.PREPARED) {
                // A plan, not proof of dispatch. Pair with the next reserve and transport attempt.
                val decision = exit.decision
                put("plannedAttempt", exit.funds.attempts + 1)
                put("firstCutHeld", decision.delayed)
                put("writes", desk.writes.size); put("reads", desk.reads.size)
                put("uniquePaths", desk.reads.distinctBy { it.second }.size)
                put("repeatPages", desk.repeatPages); put("emptyPages", desk.emptyPages)
                put("readLines", desk.readLines); put("newLines", desk.newLines)
                put("toolErrors", desk.errors); put("searches", desk.searches)
                put("emptySearches", desk.emptySearches); put("truncatedSearches", desk.truncatedSearches)
                put("repeatSearches", desk.repeatSearches)
                put("fileAsDir", desk.fileAsDir); put("missingDir", desk.missingDir)
                put("emptyNameFilter", desk.emptyNameFilter)
                put("actual", if (decision.fallback.isEmpty()) strategy.name else Strategy.C06.name)
                put("before", decision.before); put("groups", decision.groups)
                put("qualified", decision.qualified); put("selectedCount", decision.selected.size)
            }
            if (exit.profile != Profile.LEGACY && phase == Phase.ADOPTED) {
                put("sameGroup", exit.sameGroup); put("redirect", exit.redirect?.name)
                put("issuedHint", exit.issuedHint)
            }
            if (exit.profile != Profile.LEGACY && (phase == Phase.ADOPTED || phase == Phase.TURN_FAILED)) {
                put("checkedHint", exit.checkedHint); put("hintOnWire", exit.hintOnWire)
            }
            if (exit.profile != Profile.LEGACY && phase == Phase.TURN_FAILED) {
                put("failedCheck", exit.failedCheck?.name)
                put("adopted", exit.steps.count { it.parsed > 0 })
                put("pending", exit.funds.pending != 0L)
            }
        }
        file.appendText("$row\n")
    }
}

/** Not a path resolver: the entire synthetic filesystem is this trial's private map. */
internal class Desk(private val snapshot: Snapshot? = null) {
    val files = snapshot?.originals.orEmpty().toMutableMap()
    val writes = mutableListOf<Pair<Int, String>>()
    var errors = 0
    var searches = 0
    var emptySearches = 0
    var truncatedSearches = 0
    var repeatSearches = 0
    var fileAsDir = 0
    var missingDir = 0
    var emptyNameFilter = 0
    @Synchronized fun invalidScope(file: Boolean) {
        if (file) fileAsDir++ else missingDir++
    }
    // Per-trial only. Keep the same page identity as the post-submission recheck. Line coverage
    // is per current file version and includes only lines returned by workspace_read_file.
    private val seenPages = mutableSetOf<String>()
    private val covered = mutableMapOf<String, BitSet>()
    var repeatPages = 0
        private set
    var emptyPages = 0
        private set
    var readLines = 0L
        private set
    var newLines = 0L
        private set

    @Synchronized fun observePage(text: String) {
        val page = Json.parseToJsonElement(text).jsonObject
        if (!seenPages.add(fingerprint(page.toString()))) repeatPages++
        val first = page.string("startLine").toInt() - 1
        val end = page.string("endLine").toInt()
        if (first >= end) {
            emptyPages++
            return
        }
        val lines = covered.getOrPut(page.string("path")) { BitSet() }
        val before = lines.cardinality()
        lines.set(first, end)
        readLines += end - first
        newLines += lines.cardinality() - before
    }

    private val seenSearches = mutableSetOf<String>()

    @Synchronized fun observeSearch(args: String, text: String) {
        val page = Json.parseToJsonElement(text).jsonObject
        searches++
        if (page.string("searchedFiles") == "0") emptyNameFilter++
        if (page.getValue("results").jsonArray.isEmpty()) emptySearches++
        if (page.string("truncated") == "true") truncatedSearches++
        if (!seenSearches.add(fingerprint(args))) repeatSearches++
    }
    val reads = mutableListOf<Pair<Int, String>>()
    var round = 0
    var readFailure: Phase? = null
        private set
    private val layout = WorkspaceLayout("/workspace", listOf("/workspace"))
    fun save(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        val size = text.toByteArray().size
        if (snapshot == null) {
            require(path.matches(Regex("/workspace/[a-zA-Z0-9_.-]+")) && text.length <= 8192)
            require(overwrite || path !in files)
        } else {
            if (path !in snapshot.writable || !overwrite || size > 524288 || '\u0000' in text) {
                throw ToolFailure("Only overwrite existing writable Kotlin files (UTF-8, up to 512 KiB).")
            }
        }
        writes += round to path
        if (files.put(path, text) != text) covered.remove(path)
        return WorkspaceFileEntry(path, path.substringAfterLast('/'), false, size.toLong(), 0)
    }

    val tools = listOf(
        createReadFileTool(layout, { false }, { path ->
            reads += round to path
            requireNotNull(files[path]) {
                readFailure = if (path == layout.workspaceDir) Phase.READ_DIRECTORY else Phase.READ_MISSING
                "No such file"
            }
        }, { error("Text only") }),
        createWriteFileTool(layout, { false }, ::save),
    ) + if (snapshot == null) emptyList() else sourceTools(layout)
}

internal class Trial(
    private val scope: TestScope, private val db: HistoryDatabase, private val root: File,
    val strategy: Strategy, target: Int, val keep: Int = 0, observe: Boolean = true, funds: Allowance = Allowance(),
    private val exchange: ((String) -> String)? = null, private val progress: Progress? = null,
    private val profile: Profile = Profile.LEGACY, snapshot: Snapshot? = null, firstTarget: Int? = null,
) {
    val id get() = session.id
    val desk = Desk(snapshot)
    val endpoint = TrialExit(funds, exchange, profile)
    private val model = Model(modelId = profile.model, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
    private val route = ProviderSetting.OpenAI(baseUrl = profile.host, useResponseApi = profile.responses, apiKey = FAKE, models = listOf(model))
    private val initial = Conversation.ofId(Uuid.random())
    private val role = Assistant(id = initial.assistantId, chatModelId = model.id, streamOutput = false,
        reasoningLevel = if (profile.responses) ReasoningLevel.XHIGH else ReasoningLevel.OFF,
        maxTokens = profile.cap, temperature = if (profile.responses) null else 0f)
    private val settings = Settings(assistants = listOf(role), assistantId = role.id, providers = listOf(route))
    private val policy = ConversationContextPolicy(enabled = strategy != Strategy.OFF, triggerTokens = target,
        keepRecentAgentSteps = keep, allowHandoff = false)
    private val session = ConversationSession(initial.id, initial, scope.backgroundScope, db.store, {})
    private val chat get() = session.committed.value
    private val resource = TrialPolicy(strategy, session.mainInputs, firstTarget)
    private val journal = ContextJournal(scope.backgroundScope, StandardTestDispatcher(scope.testScheduler)) { root }
    private val ledger = FakeUsageRecordDAO()
    private val recorder = UsageRecorder(ledger, scope.backgroundScope)
    private val engine = TurnEngine()

    init {
        require((snapshot == null) == (profile == Profile.LEGACY))
        require(strategy != Strategy.PACED || keep == 8)
        journal.setEnabled(observe)
    }

    fun record(phase: Phase) = progress?.record(phase, endpoint, strategy, desk)

    suspend fun start() {
        record(Phase.START)
        session.initialize(load = { null }, create = {
            initial.bindConfig(settings).copy(contextState = ConversationContext(policy = policy))
        })
    }

    suspend fun turn(prompt: String): String {
        endpoint.round = ++desk.round
        session.inbox.enqueue(listOf(UIMessagePart.Text(prompt)))
        session.commitQueuedMessage((session.inbox.takeNext() as InboxTurn.Message).message)
        val result = engine.runTurn(session, Uuid.random().toString(), null) { source ->
            val local = LocalTurnScope(settings.localResources(source), source)
            val live: LiveTurn = { settings.localResources(chat, local.choices) to chat }
            fun current() = local.requestCurrent(settings.localResources(chat, local.choices), chat)
            fun history() = local.currentHistory(live, null, session.replyMessageId.value) to session.replyMessageId.value
            val reader = ConversationHistoryReader(db.archives, chat.id) { history().first.modelBranch }
            val archive = HistoryArchive(db.archives, chat.id)
            val recall = createConversationHistoryTool(reader, stages = { history().first },
                onRead = { local.research?.read(it) })
            val state = local.sessionState.definition(local.toolBinding(SESSION_STATE),
                verifyArchive = { id, bytes -> db.archives.withArchive(chat.id, id, bytes) { } }, current = ::history)
            val tools = (desk.tools + recall + state).map { tool ->
                val monitored = if (profile == Profile.LEGACY || tool.name !in setOf(LIST, READ, SEARCH)) tool
                else tool.copy(execute = { args ->
                    endpoint.hint?.let { throw ToolFailure(it) }
                    tool.execute(args).also { output ->
                        if (tool.name == SEARCH) desk.observeSearch(args.toString(), (output.single() as UIMessagePart.Text).text)
                        if (tool.name == READ) desk.observePage((output.single() as UIMessagePart.Text).text)
                    }
                })
                archive.wrap(monitored).boundTo(local.toolBinding(tool.name), allowed = ::current)
            }
            val compiler = PromptCompiler("Work with the supplied files in /workspace. Follow the user's authorization.",
                null, null, TurnAttachments(local.binding.target.capabilities, render = { _, _, _, _ -> error("media") },
                    ocr = { error("OCR") }, read = { _, _ -> error("attachments") }))
            val context = ChatTurnContext(RetryPolicy.NONE, source, compiler, local, { current() }, tools)
            val maintenance = SessionContext(session, context, { _, _, _, _ -> error("handoff") }, "",
                journal = journal, resourcePolicy = resource, onPrepared = { step, budget, _ ->
                    endpoint.prepare(resource.prepared(budget), budget, step.params.tools.map { it.name }, desk.emptySearches)
                    record(Phase.PREPARED)
                })
            val hooks = ChatStepHooks(GeneratedMediaSaver { error("media") }, session.inbox::takeNotices,
                prepareOriginal = { input, rejected ->
                    check(rejected == null)
                    if (profile != Profile.LEGACY) {
                        desk.errors = chat.messageNodes.sumOf { node -> node.selectedCandidate?.originals.orEmpty()
                            .count { it is LocalResult && it.outcome != LocalResult.Outcome.SUCCESS } }
                    }
                    // Do not pay for a follow-up after a failed or denied local operation.
                    if (exchange != null && profile == Profile.LEGACY) {
                        val failed = chat.messageNodes.asSequence().flatMap { it.selectedCandidate?.originals.orEmpty() }
                            .filterIsInstance<LocalResult>().firstOrNull { it.outcome != LocalResult.Outcome.SUCCESS }
                        if (failed != null) {
                            record(if (failed.outcome == LocalResult.Outcome.DENIED) Phase.TOOL_DENIED
                                else desk.readFailure ?: Phase.TOOL_FAILED)
                            error("Unsuccessful tool operation")
                        }
                        record(Phase.PREPARING)
                    }
                    resource.history = ContextHistory(input.history, chat.contextState, access = local.binding.access)
                    val project = compiler.preparation(context.providerSetting, context.chatParams(tools), null, context.meter)
                    maintenance.prepare(input.history, null) { projection -> project(projection.forStep(input)) }
                }) { _, _ -> error("aggregate") }
            PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
                context.agentRequest(endpoint.manager, recorder, messages, tools, maintenance::validateBudget) to hooks
            }, resumeTarget = context.resumeTarget(tools), onDurableStep = { message ->
                maintenance.onDurableStep(message)
                if (endpoint.funds.pending != 0L) {
                    val sample = session.mainInputs.samples.lastOrNull()
                    val usage = message.lastUsage?.takeIf {
                        it.completeRequest && sample?.report == InputReport.SINGLE &&
                            sample.stepId != null && sample.stepId == message.originalSite?.stepId &&
                            sample.reported == it.reportedInput && endpoint.steps.lastOrNull()?.let { sent ->
                                it.reportedInput == sent.input && it.completionTokens == sent.output && it.details?.cacheRead == sent.hit &&
                                    (profile == Profile.LEGACY || it.details?.thinking == sent.reasoning)
                            } == true
                    }
                    endpoint.funds.settle(usage?.reportedInput, usage?.completionTokens)
                    val step = endpoint.steps.last()
                    step.parsed = checkNotNull(usage?.reportedInput)
                    step.coverage = session.mainInputs.samples.count { it.measured != null }
                    step.rolling = session.mainInputs.feedback?.hits
                    step.consecutive = session.mainInputs.feedback?.consecutive
                    record(Phase.ADOPTED)
                }
            })
        }
        if (result != TurnOutcome.Completed) record(Phase.TURN_FAILED)
        if (result is TurnOutcome.Failed) throw result.error
        check(result == TurnOutcome.Completed)
        record(Phase.TURN_DONE)
        val response = chat.messageNodes.last().selectedCandidate!!.originals.filterIsInstance<ModelResponse>().last()
        return response.blocks.filterIsInstance<ResponseBlock.Content>()
            .mapNotNull { (it.part as? UIMessagePart.Text)?.text }.joinToString("")
    }

    suspend fun finish() {
        record(Phase.REOPENING)
        scope.testScheduler.runCurrent()
        val saved = db.reopen(chat.id)
        check(saved.contextState == chat.contextState)
        check(saved.messageNodes.map { it.selectedCandidate!!.originals } == chat.messageNodes.map { it.selectedCandidate!!.originals })
        val originals = saved.messageNodes.flatMap { it.selectedCandidate!!.originals }
        val responses = originals.filterIsInstance<ModelResponse>()
        val results = originals.filterIsInstance<LocalResult>()
        val calls = responses.flatMap { it.blocks.filterIsInstance<ResponseBlock.Call>() }
        if (profile == Profile.LEGACY) check(results.all { it.outcome == LocalResult.Outcome.SUCCESS })
        check(results.size == calls.size && results.map { it.callId }.toSet() == calls.map { it.id }.toSet())
        check(responses.size == endpoint.steps.size && ledger.records.size == responses.size)
        check(endpoint.received == responses.size && endpoint.funds.pending == 0L)
        check(ledger.records.sumOf { it.promptTokens } == endpoint.steps.sumOf { it.parsed })
        check(ledger.records.sumOf { it.completionTokens } == endpoint.steps.sumOf { it.output })
        check(originals.filterIsInstance<ModelAttempt>().size == responses.size)
        val events = root.listFiles().orEmpty().sortedBy { it.name }.flatMap { it.readLines() }
            .map { Json.decodeFromString<ResearchRow>(it) }.groupBy { it.link.stepId }
        val paths = mutableSetOf<String>()
        val pages = mutableSetOf<String>()
        val byCall = results.associateBy { it.callId }
        check(byCall.size == results.size)
        responses.forEachIndexed { index, response ->
            val step = endpoint.steps[index]
            val usage = checkNotNull(response.usage)
            val group = response.blocks.filterIsInstance<ResponseBlock.Call>()
            check(group.map { it.protocolId } == step.calls)
            step.results = group.map { byCall.getValue(it.id).outcome.name }
            if (profile != Profile.LEGACY) for (call in group.filter { it.name == READ }) {
                val result = byCall.getValue(call.id)
                if (result.outcome != LocalResult.Outcome.SUCCESS) continue
                val page = Json.parseToJsonElement((result.output.single() as UIMessagePart.Text).text).jsonObject
                if (!paths.add(page.string("path"))) step.repeatPath++
                if (!pages.add(fingerprint(page.toString()))) step.repeatPage++
            }
            check(response.windowKey != null && usage.reportedInput == step.input)
            check(usage.completionTokens == step.output && usage.details?.cacheRead == step.hit)
            if (journal.enabled.value) {
                val records = events.getValue(response.stepId).map { it.event }
                check(records.filterIsInstance<ResearchEvent.Sample>().single().report == InputReport.SINGLE)
                check(records.filterIsInstance<ResearchEvent.Choice>().single().outcome == step.decision.outcome)
                val dispatch = records.filterIsInstance<ResearchEvent.Attempt>().single { it.stage == ResearchStage.DISPATCH }
                check(dispatch.attemptId == response.attemptId && !dispatch.summary)
                val returned = records.filterIsInstance<ResearchEvent.Attempt>().single { it.stage == ResearchStage.RETURNED }
                // The research row records visible output; the bill includes reasoning exactly once.
                check(returned.attemptId == response.attemptId && returned.input == step.parsed && returned.cacheRead == step.hit)
                check(returned.output == step.output - (step.reasoning ?: 0) && usage.details?.thinking == step.reasoning)
                check(records.filterIsInstance<ResearchEvent.Changes>().sumOf { it.items.size } == step.decision.selected.size)
                step.recalled = records.filterIsInstance<ResearchEvent.Read>().size
                val work = records.filterIsInstance<ResearchEvent.Work>().filter { it.use == WorkUse.COMMITTED }
                step.marked = work.sumOf { it.processed.size }
                step.notes = work.count { it.processed.isEmpty() }
                val ready = records.filterIsInstance<ResearchEvent.Result>().single { it.stage == ResearchStage.READY }
                step.projections = ready.projections
                step.ms = ready.elapsedMs
            }
        }
    }
}
