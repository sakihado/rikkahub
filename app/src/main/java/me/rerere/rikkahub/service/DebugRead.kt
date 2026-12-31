package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.WorkUse
import me.rerere.rikkahub.data.ai.context.withholds
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.ai.context.displayCard
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.model.transcriptRows
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.web.dto.webConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.executionState
import me.rerere.rikkahub.data.ai.context.hasPrefix
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.sessionActions
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.InformationPolicy
import me.rerere.rikkahub.data.ai.context.AttemptTotals
import me.rerere.rikkahub.data.ai.context.InputForecast
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.maintenanceFollowUp
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.label
import me.rerere.rikkahub.data.model.replyMarks
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.web.dto.webOptions
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal enum class DebugView { MESSAGES, MESSAGE, QUEUE, CONFIG, CONTEXT, MAINTENANCE, HANDOFF, REQUEST, DUMP, RESEARCH }

private fun UIMessagePart.kind() = when (this) {
    is UIMessagePart.Text -> "text"
    is UIMessagePart.Image -> "image"
    is UIMessagePart.Audio -> "audio"
    is UIMessagePart.Video -> "video"
    is UIMessagePart.Document -> "document"
    is UIMessagePart.Reasoning -> "reasoning"
    is UIMessagePart.Notice -> "notice"
    is UIMessagePart.Tool -> "tool"
    is UIMessagePart.ServerTool -> "server_tool"
    else -> "other"
}

private fun AttemptTotals.debugCharges() = buildJsonObject {
    put("attempts", attempts)
    put("missing", missing)
    put("incomplete", incomplete)
    put("knownLow", known?.low)
    put("knownHigh", known?.high)
}

private fun InputForecast.debugForecast() = buildJsonObject {
    put("lowTokens", size.first)
    put("highTokens", size.last)
    put("commonTokens", reuse.common)
    put("possibleReuse", reuse.possible)
    put("estimatedReuse", reuse.estimate)
    put("cacheExpired", reuse.expired)
    put("cacheBlockTokens", reuse.blockTokens)
    put("tier", tier?.name)
    put("inputCostLow", inputCost?.low)
    put("inputCostHigh", inputCost?.high)
}

/** Bounded, in-memory only. Never retain StepRequest, provider settings, system text, URLs or tool payloads. */
internal fun StepRequest.debugShape(
    turn: String,
    budget: RequestBudget,
    history: ContextHistory? = null,
    expandedPrompt: String? = null,
    channel: String? = null,
    priorChat: AttemptTotals? = null,
    priorSummary: AttemptTotals? = null,
): JsonObject = buildJsonObject {
    put("turn", turn)
    put("modelId", params.model.id.toString())
    if (channel != null) put("channel", channel)
    put("measurementScope", budget.scope.name)
    put("estimatedInputTokens", budget.inputTokens)
    put("inputLimit", budget.inputLimit.takeUnless { it == Int.MAX_VALUE })
    budget.capacity?.let { limits ->
        put("windowSource", limits.source.name)
        put("windowTokens", limits.window)
        put("providerInputLimit", limits.providerInputLimit)
        put("strictInputLimit", limits.strictInputLimit)
        put("outputReserve", limits.outputReserve)
        put("inputHeadroom", budget.inputLimit.takeUnless { it == Int.MAX_VALUE }?.minus(budget.inputTokens))
    }
    put("chatSendLimit", budget.chatSendLimit.takeUnless { it == Int.MAX_VALUE })
    put("ignoredInput", budget.ignoredInput)
    put("reportedBase", budget.reportedBase)
    put("inputBasis", budget.inputBasis)
    put("localInputTokens", budget.localTokens)
    budget.costs?.let { costs ->
        put("localInputCosts", buildJsonObject {
            put("body", costs.body)
            put("promptsAndMemory", costs.promptsAndMemory)
            put("toolDefinitions", costs.toolDefinitions)
            put("toolInput", costs.toolInput)
            put("toolOutput", costs.toolOutput)
            put("toolEnvelope", costs.toolEnvelope)
            put("indexes", costs.indexes)
            put("references", costs.references)
            put("summaries", costs.summaries)
            put("attachments", costs.attachments)
            put("framing", costs.framing)
            put("mediaMargin", costs.mediaMargin)
        })
    }
    budget.comparison?.let { comparison ->
        putJsonObject("inputComparison") {
            priorChat?.let { put("priorChat", it.debugCharges()) }
            priorSummary?.let { put("priorSummary", it.debugCharges()) }
            put("baseline", comparison.baseline.debugForecast())
            put("selected", comparison.selected.debugForecast())
            put("additionalRewrite", comparison.additionalRewrite)
            put("savedTokens", comparison.savedTokens)
            put("savedBytes", comparison.savedBytes)
            put("growth", comparison.growth)
            comparison.feedback?.let { recent ->
                putJsonObject("recent") {
                    put("target", recent.preference.tokens)
                    put("targetPercent", recent.preference.percent)
                    put("steps", recent.steps)
                    put("measured", recent.measured)
                    put("hits", recent.hits)
                    put("estimatedHits", recent.estimatedHits)
                    put("measuredPercent", recent.measuredPercent)
                    put("shortfall", recent.shortfall)
                    put("excess", recent.excess)
                    put("consecutive", recent.consecutive)
                }
            }
        }
    }
    put("estimatedBodyBytes", budget.bodyBytes)
    put("bodyLimit", budget.bodyLimit)
    put("messageCount", messages.size)
    // Compare in memory. Do not export text, hashes, variable names, or replacement values.
    if (!expandedPrompt.isNullOrBlank()) {
        val system = messages.firstOrNull()?.takeIf { it.role == MessageRole.SYSTEM && it.isSynthetic }
        val text = (system?.parts?.firstOrNull() as? UIMessagePart.Text)?.text
        put("systemExpansionMatches", text != null && text.startsWith(expandedPrompt) &&
            (text.length == expandedPrompt.length || text[expandedPrompt.length] == '\n'))
    }
    if (history != null) {
        put("checkpointId", history.checkpoint?.id?.toString())
        put("sourceCount", history.branch.size)
        // Keep the projection that was used, not the one left after consuming one-time restores.
        putJsonArray("projection") {
            for (message in history.branch.takeLast(256)) {
                val units = history.units(message.id)
                add(buildJsonObject {
                    val excluded = history.excluded(message.id)
                    put("messageId", message.id.toString())
                    message.originalSite?.let { put("candidateId", it.candidateId.toString()) }
                    put("partCount", units.size)
                    put("excluded", excluded)
                    putJsonArray("representations") {
                        units.take(64).forEach { unit ->
                            add(JsonPrimitive(if (excluded) "EXCLUDED" else unit.representation.name + when {
                                unit.pinned -> ":PINNED"
                                unit.temporary -> ":ONCE"
                                else -> ""
                            }))
                        }
                    }
                })
            }
        }
    }
    put("omittedPrefix", (messages.size - 256).coerceAtLeast(0))
    putJsonArray("messages") {
        messages.takeLast(256).forEach { message ->
            add(buildJsonObject {
                put("messageId", message.id.toString())
                put("role", message.role.name)
                put("synthetic", message.isSynthetic)
                if (history != null && !message.isSynthetic && message.role == MessageRole.USER &&
                    !history.excluded(message.id)) {
                    val source = history.byId[message.id]
                    if (source?.role == MessageRole.USER && source.parts.isNotEmpty() && source.parts.all { it is UIMessagePart.Text }) {
                        val exact = source.parts.size == message.parts.size && source.parts.indices.all { i ->
                            (source.parts[i] as UIMessagePart.Text).text == (message.parts[i] as? UIMessagePart.Text)?.text
                        }
                        put("sourceTextExact", exact)
                    }
                }
                put("textChars", message.parts.sumOf { (it as? UIMessagePart.Text)?.text?.length ?: 0 })
                put("partCount", message.parts.size)
                putJsonArray("parts") { message.parts.take(64).forEach { add(JsonPrimitive(it.kind())) } }
            })
        }
    }
    putJsonArray("tools") { params.tools.take(128).forEach { add(JsonPrimitive(it.name.take(128))) } }
}

private fun List<UIMessagePart>.partList(history: ContextHistory? = null, id: Uuid? = null, active: Boolean = false) = kotlinx.serialization.json.buildJsonArray {
    forEachIndexed { index, part ->
        add(buildJsonObject {
            val site = history?.cards?.get(id)?.locate(index)
            if (site != null) {
                put("originalId", site.first.toString())
                put("block", site.second)
            }
            put("index", index)
            put("type", part.kind())
            if (part.isDebugAttachment()) put("omitted", part.isOmitted())
            when (part) {
                is UIMessagePart.Document -> put("name", part.fileName.take(256))
                is UIMessagePart.Tool -> {
                    put("name", part.toolName)
                    put("callId", part.toolCallId)
                    put("owner", part.owner.name)
                    put("pending", active && part.isPending)
                    put("interrupted", part.isInterrupted)
                    put("executed", part.executionState() == "RETURNED")
                    put("state", part.executionState())
                    put("retired", part.retired)
                    if (history != null && part.toolName == SESSION_STATE) {
                        val action = ((part.inputAsJson() as? JsonObject)?.get("action") as? JsonPrimitive)?.content
                        put("sessionAction", action?.takeIf { it in sessionActions } ?: "unknown")
                        val committed = history.state.work.any {
                            it.branch.lastOrNull() == (site?.first ?: id) && it.throughParts == (site?.second ?: index) + 1 && history.ids.hasPrefix(it.branch) &&
                                history.workSources.matches(it)
                        }
                        put("sessionChange", if (committed) "committed" else "unknown")
                    }
                }
                is UIMessagePart.ServerTool -> put("name", part.toolName)
                is UIMessagePart.Notice -> put("title", part.title.take(256))
                else -> Unit
            }
        })
    }
}

/** Render the immutable live snapshot, never a second copy of the transcript in the diagnostics registry. */
internal suspend fun debugReadView(
    args: JsonObject,
    chat: Conversation,
    inbox: InboxState,
    inputs: LocalOptions,
    request: JsonObject?,
    running: Boolean = false,
    dump: ((String?) -> String?)? = null,
    queryOptions: suspend () -> ConversationOptions = { chat.options(inputs, false, ToolEnvironment()) },
    meter: RequestMeter = AppRequestMeter,
    information: InformationPolicy = InformationPolicy.AGENT,
    journal: ContextJournal? = null,
    samples: me.rerere.rikkahub.data.ai.context.MainInputWindow? = null,
    reader: () -> ConversationHistoryReader,
): JsonObject {
    val view = DebugView.valueOf(args.stringArg("view").uppercase())
    val offset = if ("offset" in args) args.intArg("offset").coerceAtLeast(0) else 0
    val limit = if ("limit" in args) args.intArg("limit").coerceIn(1, 20) else 6
    fun page(text: String) = buildJsonObject {
        val body = text.drop(offset).take(8000)
        put("text", body)
        put("totalChars", text.length)
        if (text.length - offset > body.length) put("nextOffset", offset + body.length)
    }
    return when (view) {
        DebugView.RESEARCH -> checkNotNull(journal).researchPage(chat, inputs,
            if ("stepId" in args) Uuid.parse(args.stringArg("stepId")) else null,
            if ("cursor" in args) args.stringArg("cursor") else null, limit)
        DebugView.MESSAGES -> {
            val resumeId = chat.continuableId(inputs.resources.target?.source, running)
            val activeId = chat.replyNode?.currentMessage?.id
            val includeText = if ("includeText" in args) args.boolArg("includeText") else true
            val history = ContextHistory(chat)
            val authorized = ContextHistory(chat, inputs.resources.access)
            val facts = authorized.facts
            val rows = chat.messageNodes.asReversed().asSequence().flatMap { node ->
                node.messages.asSequence().withIndex().map { (index, message) -> Triple(node, index, history.displayCard(message)) }
            }.drop(offset).take(limit + 1).toList()
            buildJsonObject {
                put("branchVersion", history.branchVersion)
                put("explicitActiveRefs", history.work.active.size)
                put("processedJudgements", authorized.work.processed.size)
                put("automaticActiveParts", facts.inferredActive(information))
                if (rows.size > limit) put("nextOffset", offset + limit)
                putJsonArray("messages") {
                    rows.take(limit).forEach { (node, index, message) ->
                        add(buildJsonObject row@{
                            put("nodeId", node.id.toString())
                            put("index", index)
                            put("selected", node.selectIndex == index)
                            put("messageId", message.id.toString())
                            put("role", message.role.name)
                            val status = history.statusFor(message.id)
                            if (chat.hiddenFromDebug(message.id)) {
                                // An authorized observer can inspect visibility and request re-inclusion,
                                // but must not receive originals, summaries, tool facts or attachment names.
                                put("excluded", true)
                                put("canContinue", false)
                                if (status != null) putJsonObject("context") {
                                    put("version", status.version)
                                    put("excluded", true)
                                }
                                return@row
                            }
                            val text = message.toText()
                            put("textChars", text.length)
                            if (includeText) {
                                put("text", text.take(1200))
                                put("truncated", text.length > 1200)
                            }
                            put("stopReason", message.stopReason?.name)
                            if (message.role == MessageRole.ASSISTANT) {
                                put("sources", JsonInstant.encodeToJsonElement(message.replyMarks()))
                                put("lastSource", message.lastRequestSource?.label())
                                put("usage", JsonInstant.encodeToJsonElement(message.usage))
                                put("lastUsage", JsonInstant.encodeToJsonElement(message.lastRequestUsage()))
                            }
                            put("partCount", message.parts.size)
                            if (message.committedPartCount == null) {
                                put("committedPartCount", JsonNull)
                            } else {
                                put("committedPartCount", message.committedPartCount!!)
                            }
                            put("canContinue", message.id == resumeId)
                            put("parts", message.parts.partList(history, message.id, message.id == activeId))
                            status?.let {
                                val exported = if (includeText) it else it.copy(summary = null)
                                put("context", JsonInstant.encodeToJsonElement(exported))
                            }
                        })
                    }
                }
            }
        }
        DebugView.MESSAGE -> {
            val message = chat.messageById(Uuid.parse(args.stringArg("messageId")))
            require(!chat.hiddenFromDebug(message.id))
            if ("index" !in args) return page(message.toText())
            val index = args.intArg("index")
            when (val part = message.parts[index]) {
                is UIMessagePart.Text -> page(part.text)
                is UIMessagePart.Notice -> page(part.text)
                is UIMessagePart.Tool, is UIMessagePart.ServerTool -> {
                    val candidate = chat.getMessageNodeByMessageId(message.id)?.candidates?.singleOrNull { it.id == message.id }
                    val (sourceId, block) = if (candidate == null) message.id to index else {
                        val row = candidate.originalRows().transcriptRows().single { index in it.start until it.end }
                        row.original.id to index - row.start
                    }
                    val result = reader().read(partRef(sourceId, block), offset)
                    buildJsonObject {
                        put("text", result.content)
                        put("totalChars", result.totalChars)
                        if (result.hasMore) put("nextOffset", result.offset + result.content.length)
                    }
                }
                else -> error("Only message text and tools are readable")
            }
        }
        DebugView.QUEUE -> buildJsonObject {
            put("paused", inbox.paused)
            if (inbox.items.size - offset > limit) put("nextOffset", offset + limit)
            putJsonArray("items") {
                inbox.items.drop(offset).take(limit).forEach { item ->
                    add(buildJsonObject {
                        put("itemId", item.id.toString())
                        when (item) {
                            is QueuedMessage -> {
                                put("text", item.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.take(2048))
                                put("parts", item.parts.partList())
                                put("answer", item.answer)
                                put("editing", item.isEditing)
                            }
                            is QueuedNotice -> put("notice", item.notice.title.take(256))
                        }
                    })
                }
            }
        }
        DebugView.CONFIG -> buildJsonObject {
            put("title", chat.title)
            put("customSystemPrompt", chat.customSystemPrompt)
            val options = queryOptions()
            put("modelId", options.selected.modelId?.toString())
            put("config", JsonInstant.encodeToJsonElement(webConfig(options.selected)))
            put("options", JsonInstant.encodeToJsonElement(options.webOptions()))
            put("localTools", JsonInstant.encodeToJsonElement(options.selected.localTools))
            put("exposedLocalTools", JsonInstant.encodeToJsonElement(options.exposed.local))
            val models = inputs.models.values
            if (models.size - offset > limit) put("nextOffset", offset + limit)
            putJsonArray("models") {
                models.drop(offset).take(limit).forEach { model ->
                    add(buildJsonObject {
                        put("modelId", model.id.toString())
                        put("name", model.displayName)
                        put("channel", model.channel)
                    })
                }
            }
        }
        DebugView.MAINTENANCE -> {
            val options = if ("options" in args) args.maintenanceOptions() else MaintenanceOptions()
            val preview = chat.previewMaintenance(inputs.resources, options, MaintenanceOrigin.DEBUG,
                meter, journal, samples, offset, limit, information)
            JsonInstant.encodeToJsonElement(preview).jsonObject
        }
        DebugView.CONTEXT -> {
            val history = ContextHistory(chat)
            buildJsonObject {
                put("branchVersion", history.branchVersion)
                put("policy", JsonInstant.encodeToJsonElement(chat.contextState.policy))
                put("maintenance", JsonInstant.encodeToJsonElement(chat.contextState.records.takeLast(10)))
                put("followUp", JsonInstant.encodeToJsonElement(history.maintenanceFollowUp()))
                if (history.checkpoints.size - offset > limit) put("nextOffset", offset + limit)
                putJsonArray("checkpoints") {
                    history.checkpoints.asReversed().drop(offset).take(limit).forEach { checkpoint ->
                        add(buildJsonObject {
                            put("checkpointId", checkpoint.id.toString())
                            put("parent", checkpoint.parentId?.toString())
                            put("chars", checkpoint.handoff.length)
                            put("covered", checkpoint.covered.size)
                        })
                    }
                }
            }
        }
        DebugView.HANDOFF -> page(ContextHistory(chat).checkpoints.single {
            it.id == Uuid.parse(args.stringArg("checkpointId"))
        }.handoff)
        DebugView.REQUEST -> {
            if (request == null) return buildJsonObject { put("available", false) }
            val rows = setOf("messages", "projection")
            buildJsonObject {
                var more = false
                for ((key, value) in request) {
                    if (key in rows && value is JsonArray) {
                        put(key, JsonArray(value.asReversed().drop(offset).take(limit)))
                        if (value.size - offset > limit) more = true
                    } else put(key, value)
                }
                if (more) put("nextOffset", offset + limit)
            }
        }
        DebugView.DUMP -> {
            val requestId = if ("requestId" in args) args.stringArg("requestId") else null
            val exported = dump?.invoke(requestId) ?: return buildJsonObject { put("available", false) }
            page(exported)
        }
    }
}

/** The files are not an authorization index. Match each step back to a still selected candidate;
 * old material coordinates are released only on the current, authorized branch. */
private suspend fun ContextJournal.researchPage(
    chat: Conversation, inputs: LocalOptions, stepId: Uuid?, cursor: String?, limit: Int,
): JsonObject {
    val access = inputs.resources.access
    val state = chat.contextState
    val history = ContextHistory(chat, access)
    val steps = buildMap {
        for (node in chat.messageNodes) {
            val answer = node.selectedCandidate ?: continue
            if (answer.id in state.excludedMessages || answer.questionId in state.excludedMessages ||
                answer.originals.any { it.id in state.excludedMessages }) continue
            for (step in answer.originals.filterIsInstance<ModelStep>()) put(step.id, answer.id to step.executionId)
        }
    }
    val materials = history.modelBranch.associateBy { it.id }
    fun visible(id: Uuid, index: Int?): Boolean {
        val row = materials[id] ?: return false
        if (index == null) return true
        return row.parts.getOrNull(index)?.let { !access.withholds(it) } == true
    }
    val work by lazy { state.work.associateBy { it.version } }
    val allowedTools by lazy {
        history.modelBranch.evidence().filter { item ->
            val site = item.source()
            site.partIndex != null && visible(site.messageId, site.partIndex)
        }.mapTo(hashSetOf()) { it.ref }
    }
    val page = read(chat.id, stepId, cursor, limit) { row ->
        val link = row.link
        if (steps[link.stepId] != (link.candidateId to link.executionId)) return@read false
        when (val event = row.event) {
            is ResearchEvent.Sample -> visible(event.responseId, null)
            is ResearchEvent.Read -> visible(event.originalId, event.index)
            is ResearchEvent.DecisionCopy -> visible(event.originalId, null) && visible(event.anchor, null)
            is ResearchEvent.Fallback -> visible(event.originalId, event.index)
            is ResearchEvent.Processed -> visible(event.originalId, event.index)
            is ResearchEvent.Staged -> visible(event.originalId, event.index) && event.refs.all { it in allowedTools }
            is ResearchEvent.Changes -> event.items.all { visible(it.originalId, it.index) }
            is ResearchEvent.Work -> {
                val change = work[event.version.toHexString()]
                change != null && event.processed.all { it in allowedTools } && change.branch.lastOrNull() == event.originalId && history.ids.hasPrefix(change.branch) &&
                    visible(event.originalId, event.through - 1) && (history.workSources.matches(change) ||
                        event.use == WorkUse.INVALID && change.branch.all { it in materials })
            }
            else -> true
        }
    }
    return buildJsonObject {
        put("retainedSinceMs", page.retainedSince)
        put("incompletePage", page.incomplete)
        put("lossesThisProcess", page.lossesThisProcess)
        put("bestEffort", true)
        page.next?.let { put("nextCursor", it) }
        putJsonArray("events") {
            for (row in page.rows) add(buildJsonObject {
                put("time", row.time)
                put("candidateId", row.link.candidateId.toString())
                put("executionId", row.link.executionId.toString())
                put("stepId", row.link.stepId.toString())
                put("preparationId", row.link.preparationId.toString())
                put("detail", Json.encodeToJsonElement<ResearchEvent>(row.event))
            })
        }
    }
}
