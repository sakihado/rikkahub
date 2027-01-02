package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.ai.util.originalReplayLimits
import me.rerere.rikkahub.data.ai.contextMaterials
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.modelChoice
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.canReferenceServer
import me.rerere.ai.util.executionFacts
import me.rerere.ai.util.foldableBatches
import me.rerere.ai.util.historyEvidence
import me.rerere.ai.util.inspectToolPayloads
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.ai.tools.sessionReceipt
import me.rerere.rikkahub.data.model.*
import kotlin.uuid.Uuid

// Idle planning can suspend while inspecting local evidence. A model switch leaves messages
// and context_state intact, but must invalidate the preview before dispatch and at commit.
internal val Conversation.maintenanceTarget get() =
    "$id:$assistantId:${config?.modelChoice}:${config?.acp != null}:${config?.bindingProblem}:" +
        fingerprint(me.rerere.rikkahub.utils.JsonInstant.encodeToString(config?.role))

internal data class AttachmentSummary(val count: Int, val omitted: Int)

/** A snapshot scoped to the selected branch. Cursor validation is separate from unit visibility. */
class ContextHistory(
    val original: List<UIMessage>,
    val state: ConversationContext,
    private val idleTarget: String? = null,
    private val access: DataAccess? = null,
    private val directory: List<MessageNode>? = null,
    private val pendingCalls: List<UIMessagePart.Tool> = emptyList(),
) {
    constructor(conversation: Conversation, access: DataAccess? = null) : this(
        conversation.messageNodes.contextMaterials(), conversation.contextState, conversation.maintenanceTarget, access, conversation.messageNodes, conversation.pendingToolCalls,
    )

    fun forAccess(grant: DataAccess) = ContextHistory(original, state, idleTarget, grant, directory, pendingCalls)

    // Keep the same visibility through trims, restores and remeasurement. Null is the user's
    // transcript; a model with neither grant receives an explicit empty DataAccess instead.
    fun copy(state: ConversationContext = this.state, original: List<UIMessage> = this.original) =
        ContextHistory(original, state, idleTarget, access, directory, pendingCalls)

    private val committed = original.map { row ->
        val message = row.withoutUncommittedPreview()
        if (message.originalSite?.candidateId in state.ignoreSignatures) message.copy(ignoreGoogleThoughtSignatures = true)
        else message
    }
    private val authorized = if (access == null) committed else committed.map { access.projectTools(it) }
    val branch = authorized.withOmissions(state.omitted)
    val nodeIds = original.map { it.answerOrInput }.distinct()
    val modelBranch = state.modelHistory(branch)
    private val visibleIds = modelBranch.mapTo(hashSetOf()) { it.id }
    fun excluded(id: Uuid) = id !in visibleIds

    /** Counts user-visible originals from the canonical branch, not placeholders in a request projection. */
    internal fun attachmentSummary(): AttachmentSummary {
        var count = 0
        var omitted = 0
        fun countPart(part: UIMessagePart) {
            if (!part.isAttachmentPart()) return
            count++
            if (part.isOmitted()) omitted++
        }
        for (message in modelBranch) for (part in message.parts) {
            if (part is UIMessagePart.Tool && part.isLocallyOwned) part.output.forEach(::countPart)
            else countPart(part)
        }
        return AttachmentSummary(count, omitted)
    }

    // A notice can follow the response. Only the local call's own durable row can confirm it.
    val committedReply get() = committed.last { it.originalSite == null || it.role == MessageRole.ASSISTANT }.also {
        check(!excluded(it.id) && it.committedPartCount == it.parts.size &&
            (it.originalSite != null || it == original.last()))
    }

    val ids = branch.map { it.id }
    internal val facts by lazy { HistoryFacts(this) }
    val modelPositions by lazy { modelBranch.withIndex().associate { it.value.id to it.index } }
    private val positions by lazy { ids.withIndex().associate { it.value to it.index } }
    fun position(message: UIMessage) = positions.getValue(message.id)
    val byId = branch.associateBy { it.id }
    private val summaries = state.summaries.associateBy { it.source }
    val checkpoints: List<ContextCheckpoint> = buildList {
        var cursor = 0
        var parent: Uuid? = null
        for (entry in state.checkpoints) {
            if (entry.handoff.isBlank()) continue
            if (entry.evidence != null) {
                // Version only the selected parts. A withheld result invalidates its own stage,
                // not independent stages that merely crossed the same message.
                if (matchesStage(entry)) add(entry)
                continue
            }
            // Only legacy rolling summaries share a contiguous cursor and include their parent.
            if (entry.parentId != parent || branch.firstOrNull()?.originalSite != null) continue
            if (entry.covered.isEmpty() && entry.batch == null && entry.replaced.isNullOrEmpty()) continue
            if (cursor + entry.covered.size > branch.size) continue
            if (!entry.covered.withIndex().all { (i, source) ->
                    val message = branch[cursor + i]
                    source.id == message.id && source.partCount == message.parts.size &&
                        (source.version == null || source.version == message.version())
                }) continue
            val batch = entry.batch
            if (batch != null) {
                val user = branch.getOrNull(cursor + entry.covered.size)
                val reply = branch.getOrNull(cursor + entry.covered.size + 1)
                if (user?.id != batch.userId || reply?.id != batch.replyId || batch.throughParts !in 1 until reply.parts.size) continue
                if (batch.version != null && reply.version(batch.throughParts) != batch.version) continue
                if (batch.userVersion != null && user.version() != batch.userVersion) continue
                val last = reply.parts.take(batch.throughParts).filterIsInstance<UIMessagePart.Tool>().lastOrNull()
                if (last?.toolCallId != batch.lastCallId || !last.isExecuted) continue
            }
            if (entry.replaced?.any { slice ->
                    val source = byId[slice.messageId]
                    source == null || slice.parts.any { it !in source.parts.indices }
                } == true) continue
            // Excluded evidence cannot support a handoff. Legacy checkpoints conservatively cover all source parts.
            if (state.excludedMessages.isNotEmpty() && entry.sources().any { it in state.excludedMessages }) continue
            // Some pre-version rolling summaries have only coordinates. They also carry their
            // parent's material, so skip the entry without advancing the validated chain.
            if (access != null && entry.slices().any { slice ->
                    val message = byId.getValue(slice.messageId)
                    slice.parts.any { access.withholds(message.parts[it]) }
                }) continue
            add(entry)
            parent = entry.id
            cursor += entry.covered.size
        }
    }
    val checkpoint get() = checkpoints.lastOrNull()
    val appliedCheckpoint get() = checkpoints.lastOrNull { it.applied }
    val baseline = checkpoints.lastOrNull { it.evidence == null }
    val stages by lazy {
        checkpoints.filter { it.evidence != null }.sortedWith(compareBy(
            { positions.getValue(it.anchorId) }, { it.batch?.throughParts ?: Int.MAX_VALUE },
        ))
    }
    private val receipts by lazy { HistoryReceipts(this) }
    private val start by lazy {
        val visited = checkpoints.filter { it.applied }.flatMapTo(mutableSetOf()) { entry -> entry.covered.map { it.id } }
        ids.indexOfFirst { it !in visited }.let { if (it < 0) ids.size else it }
    }
    internal val workSources by lazy { state.workSources(authorized) }
    internal var noteOrigins: NoteOrigins? = null
    internal var baselineResearch: ContextResearch? = null
    val work by lazy { resolveWork() }
    val decisionCopies by lazy { decisionCopies() }
    val usedDecisions by lazy {
        if (state.decisionReferences.isEmpty()) emptyMap() else decisionCopies.filterValues { it in state.decisionReferences }
    }
    val liveRetain = state.retain.filter { once ->
        if (once.replyId != null) nodeIds == once.branch && nodeIds.lastOrNull() == once.replyId
        else nodeIds.hasPrefix(once.branch) && nodeIds.drop(once.branch.size).let { suffix ->
            val openings = branch.filter { it.answerOrInput in suffix && it.startsTurn }
            openings.size <= 1 && suffix.dropLast(1).all { id -> openings.any { it.id == id } }
        }
    }
    private val temporary = liveRetain.mapTo(mutableSetOf()) { it.source }
    private val trims = state.trimmed.groupBy { it.messageId }
    private val order = checkpoints.mapIndexed { i, entry -> entry.id to i }.toMap()
    private val first = mutableMapOf<Pair<Uuid, Int>, Uuid>()
    private val last = mutableMapOf<Pair<Uuid, Int>, Uuid>()

    init {
        for (entry in checkpoints) {
            if (!entry.applied) continue
            for (slice in entry.slices()) for (index in slice.parts) {
                val key = slice.messageId to index
                first.putIfAbsent(key, entry.id)
                last[key] = entry.id
            }
        }
    }

    fun summary(message: UIMessage) = if (summaries.isEmpty()) null else summaries[message.bodySource()]
    private val resolved by lazy { branch.associate { it.id to lazy { resolve(it) } } }
    internal fun units(id: Uuid) = resolved[id]?.value.orEmpty()
    internal val units by lazy { modelBranch.flatMap { units(it.id) } }

    val limits by lazy {
        modelBranch.originalReplayLimits { row ->
            // Applied slices alone are not visibility: pins, NEXT and a newer body
            // summary may put parts back. Resolve coverage before applying trim flags.
            if (last.isEmpty() || row.parts.indices.none { (row.id to it) in last }) row.parts
            else classify(row, allowReference = false).filterNot { it.covered }.map { it.part }
        }
    }

    private fun classify(message: UIMessage, allowReference: Boolean): List<ContextUnit> {
        val summary = summary(message)
        val marked = trims[message.id].orEmpty().groupBy { it.partIndex }
        val hasIntent = state.pins.isNotEmpty() || temporary.isNotEmpty()
        val body = if (hasIntent) message.bodySource() else null
        return message.parts.mapIndexed { index, part ->
            val key = message.id to index
            val text = part is UIMessagePart.Text
            val source = when {
                !hasIntent -> null
                text -> body
                part.callId != null -> ContextSource(message.id, index, message.blockVersion(index))
                else -> null
            }
            val pin = source != null && source in state.pins
            val once = source != null && source in temporary
            val useSummary = text && summary != null && !pin
            val override = useSummary && (order[summary.after] ?: -1) >= (order[last[key]] ?: 0)
            val ref = marked[index]?.singleOrNull()?.takeIf {
                it.toolCallId == part.callId && (it.version == null && message.originalSite == null ||
                    it.version == message.blockVersion(index))
            }
            val withheld = access?.withholds(part) == true
            val representation = when {
                withheld || pin || part.decision || part.lacksFinalResult -> part.normalRepresentation()
                key in last && !once && !override -> Representation.COVERED
                useSummary -> Representation.SUMMARY
                text && !once && message.id in usedDecisions -> Representation.REFERENCE
                allowReference && !once && ref != null && part.recoverable &&
                    (part !is UIMessagePart.ServerTool || message.canReferenceServer()) -> Representation.REFERENCE
                else -> part.normalRepresentation()
            }
            ContextUnit(message.id, index, part, pin, once, first[key], representation, withheld, ref)
        }
    }

    private fun resolve(message: UIMessage): List<ContextUnit> {
        val items = classify(message, allowReference = message.id in trims && limits[message.id]?.trim != false)
        if (items.none { it.intent?.foldCall == true }) return items
        // Re-check membership on every new snapshot. A pin, edit, restore or changed prefix may break a batch.
        val valid = if (limits[message.id]?.fold == false) emptySet() else {
            message.foldableBatches(message.id == modelBranch.lastOrNull()?.id) { i ->
                items[i].intent?.foldCall == true && items[i].representation == Representation.REFERENCE
            }.flatMapTo(mutableSetOf()) { it }
        }
        return items.map { unit ->
            when {
                unit.index in valid -> unit.copy(folded = true)
                // A legacy mixed reply has no independent response witness. In v2 a broken fold
                // keeps its authorized result references, never a guess at a smaller native group.
                unit.representation == Representation.REFERENCE && unit.intent?.foldCall == true &&
                    message.originalSite == null -> unit.copy(representation = unit.part.normalRepresentation())
                else -> unit
            }
        }
    }

    /** Full transcript for UI. Only the copy used for tool cards carries presentation metadata. */
    fun display(message: UIMessage, keepResults: Set<Int> = emptySet()): UIMessage {
        if (message.id !in trims) return message
        val refs = units(message.id).mapNotNull { unit ->
            if (unit.representation != Representation.REFERENCE || unit.index in keepResults) null
            else unit.intent?.copy(foldCall = unit.folded)
        }
        return message.markTrimmedOutputs(refs)
    }

    // Only the resolved snapshot can supply note text. Obsolete updates and view results are not
    // independent evidence: keep the protocol pair, not a second copy of a possibly invalid note.
    private fun requestDisplay(message: UIMessage, keepResults: Set<Int> = emptySet()): UIMessage {
        val marked = display(message, keepResults)
        if (marked.parts.none { it.isDerivedReceipt }) return marked
        return marked.copy(parts = marked.parts.map { part ->
            if (part is UIMessagePart.Tool && part.toolName == "conversation_history") receipts.project(part)
            else part.sessionReceipt()
        })
    }

    /** Only markers and batch boundaries use the original coordinates. The protocol
     * payload and the user group come from the same active view as a real request. */
    fun trimOriginal(visible: UIMessage): UIMessage {
        val row = byId.getValue(visible.id)
        return if (row === visible) row else requestDisplay(row)
    }

    internal fun project(message: UIMessage, keepResults: Set<Int> = emptySet(), include: (ContextUnit) -> Boolean): UIMessage? {
        val selected = projectUnits(message, include, keepResults) ?: return null
        return if (message.originalSite?.imported == true) selected.importedBody() else selected
    }

    private fun projectUnits(
        message: UIMessage, include: (ContextUnit) -> Boolean, keepResults: Set<Int> = emptySet(),
        onTool: ((Int, UIMessagePart) -> Unit)? = null,
    ): UIMessage? {
        if (excluded(message.id)) return null
        val selected = units(message.id).filter { !it.covered && include(it) }
        if (selected.isEmpty()) return null
        if (selected.singleOrNull()?.let { it.part is UIMessagePart.Text && it.representation == Representation.REFERENCE } == true) {
            return message.decisionPointer()
        }
        val replace = selected.lastOrNull { it.representation == Representation.SUMMARY }
        val replacement = replace?.let { checkNotNull(summary(message)) }
        val site = message.originalSite
        // A summary, partial slice or omitted attachment keeps the same input ID. It
        // must not certify private output generated against the complete question.
        val marked = if (site != null && message.role == MessageRole.USER &&
            (replace != null || selected.size != message.parts.size || selected.any { it.part.isOmitted() })) {
            // The UUID owns edits and trims; only a content-bound witness can certify
            // this rendition. Older UUID-only summary witnesses cannot match it.
            val view = selected.joinToString { "${it.index}:${it.part.isOmitted()}" } + ":" +
                replacement?.let { "${it.id}:${fingerprint(it.text)}" }
            message.copy(originalSite = site.copy(inputView = fingerprint(view)))
        } else requestDisplay(message, keepResults)
        val verbatim = selected.any { (it.pinned || it.temporary) && it.part is UIMessagePart.Text }
        if (replace == null && selected.size == message.parts.size && !verbatim) {
            if (onTool != null) marked.parts.forEachIndexed { index, part -> if (part.callId != null) onTool(index, part) }
            return marked
        }
        val fragment = selected.size != message.parts.size && units(message.id).any { it.covered }
        val absentBatches = if (fragment) units(message.id).filter { it.covered }.mapNotNullTo(mutableSetOf()) { it.batch }
            else emptySet()
        val unsafeReplay = fragment && message.parts.any {
            !it.metadata.isNullOrEmpty() || it is UIMessagePart.Reasoning ||
                it is UIMessagePart.ServerTool || it is UIMessagePart.Tool && it.followingPartCount > 0
        }
        val origins = mutableListOf<Int?>()
        val parts = selected.mapNotNull { unit ->
            val projected = when {
                unit === replace -> UIMessagePart.Text(
                    "[Historical ${message.role.name} summary, not a new request]\n" + checkNotNull(replacement).text,
                ).verbatim().from(ProjectedText.SUMMARY)
                verbatim && unit.part is UIMessagePart.Text && unit.representation != Representation.SUMMARY -> unit.part.verbatim()
                unit.representation == Representation.SUMMARY -> null
                (unsafeReplay || unit.batch in absentBatches) && unit.firstCoverage != null &&
                    unit.part is UIMessagePart.Tool && !unit.part.lacksFinalResult &&
                    unit.representation != Representation.REFERENCE -> {
                    val tool = marked.parts[unit.index] as UIMessagePart.Tool
                    tool.historyEvidence(message.historyRef(unit.index))
                }
                unsafeReplay && unit.firstCoverage != null && unit.part is UIMessagePart.ServerTool ->
                    unit.part.historyEvidence(message.historyRef(unit.index))
                else -> marked.parts[unit.index]
            }
            if (unit.part.callId != null && projected != null) onTool?.invoke(unit.index, projected)
            // Summaries and tool evidence are new text, not provider output at the new index.
            if (projected != null) origins.add(unit.index.takeIf {
                unit !== replace && (projected !is UIMessagePart.Text || unit.part is UIMessagePart.Text)
            })
            projected
        }
        if (parts.isEmpty()) return null
        return marked.projectParts(parts, origins::get)
    }

    val readIndexes by lazy { visibleIndexes() }
    val indexedRows by lazy {
        buildMap { for (group in readIndexes) for (slice in group.slices) put(slice.messageId, group) }
    }

    private val requestRows by lazy {
        val slots = mutableMapOf<Uuid, MutableList<Pair<Int, UIMessagePart>>>()
        val rows = modelBranch.mapNotNull { message ->
            val group = indexedRows[message.id]
            if (group != null) return@mapNotNull if (group.first == message.id) group.marker(message) else null
            if (message.originalSite?.imported == true) project(message) { true }
            else projectUnits(message, { true }) { index, rendered ->
                slots.getOrPut(message.id) { mutableListOf() }.add(index to rendered)
            }
        }
        baselineResearch?.let { research ->
            for (id in trims.keys) {
                if (excluded(id) || id in indexedRows) continue
                // The row's request display already resolved the intent and protocol group.
                val resolvedRow = resolved[id]?.takeIf { it.isInitialized() }?.value ?: continue
                for (unit in resolvedRow) {
                    val ref = unit.intent ?: continue
                    if (unit.withheld || unit.covered || unit.pinned || unit.temporary) continue
                    if (unit.representation == Representation.REFERENCE && (!ref.foldCall || unit.folded) && !ref.indexed) continue
                    research.record {
                        val intended = when {
                            ref.indexed -> Presentation.COMPACT_INDEX
                            ref.foldCall -> Presentation.SHORT_RECORD
                            else -> Presentation.RESULT_REFERENCE
                        }
                        val effective = when {
                            unit.folded -> Presentation.SHORT_RECORD
                            unit.representation == Representation.REFERENCE -> Presentation.RESULT_REFERENCE
                            unit.representation == Representation.PREVIEW -> Presentation.PREVIEW
                            else -> Presentation.ORIGINAL
                        }
                        ResearchEvent.Fallback(id, unit.index, ref.version?.let { Uuid.parseHex(it) }, intended, effective)
                    }
                }
            }
        }
        rows to slots
    }
    val active get() = requestRows.first
    internal fun renderedTools(id: Uuid): List<Pair<Int, UIMessagePart>> = requestRows.second[id].orEmpty()

    /** Lightweight status index: no request transformations, OCR, or per-row history walks. */
    val branchVersion by lazy {
        if (branch.none { it.originalSite != null }) fingerprint(ids.joinToString() + checkpoint?.id + ":" + state.hashCode())
        else fingerprint(buildString {
            append(idleTarget).append(':').append(me.rerere.rikkahub.utils.JsonInstant.encodeToString(state))
            directory?.forEach { node ->
                append(node.id).append(node.selectedId)
                node.candidates?.forEach { append(it.id).append(it.originals.lastOrNull()?.id) }
            }
            for (row in branch) append(row.id).append(row.originalSite).append(row.stopReason)
        })
    }
    // Include inactive alternatives: changing branch or re-including a message must not revive stale handoffs.
    private val dependentRoots by lazy {
        val roots = mutableMapOf<Uuid, MutableSet<Uuid>>()
        for (entry in state.checkpoints) for (source in entry.sources()) {
            roots.getOrPut(source) { mutableSetOf() }.add(entry.id)
        }
        // ConversationContext.excludes hides a supplement with its opening question, not
        // the rest of the answer. Index only dependencies on actual handoff evidence.
        fun link(question: Uuid, supplement: Uuid) {
            val stages = roots[supplement] ?: return
            roots.getOrPut(question) { mutableSetOf() }.addAll(stages)
        }
        if (roots.isNotEmpty()) {
            if (directory != null) {
                // Include inactive answers without rendering their transcripts.
                for (node in directory) for (candidate in node.candidates.orEmpty()) {
                    val question = candidate.questionId ?: continue
                    for (step in candidate.originals) if (step is ModelStep) {
                        for (input in step.supplements) link(question, input)
                    }
                }
            } else for (row in branch) {
                val site = row.originalSite ?: continue
                if (site.supplement) link(checkNotNull(site.questionId), row.id)
            }
        }
        roots
    }
    private val affectedByRoot = mutableMapOf<Uuid, Set<Uuid>>()
    fun affectedHandoffs(id: Uuid): Set<Uuid> {
        val roots = dependentRoots[id] ?: return emptySet()
        fun family(root: Uuid) = affectedByRoot.getOrPut(root) { state.descendants(root) + root }
        return if (roots.size == 1) family(roots.first()) else roots.flatMapTo(mutableSetOf(), ::family)
    }

    private val rows by lazy { branch.associate { it.id to lazy { status(it) } } }
    val pendingById by lazy { pendingCalls.associateBy { it.approvalId } }
    fun locateCard(id: Uuid, index: Int) = cards[id]?.locate(index)

    internal val cards by lazy {
        val selected = directory.orEmpty().mapNotNull { it.selectedCandidate }.associateBy { it.id }
        branch.groupBy { it.answerOrInput }.filterKeys { it !in byId }.mapValues { (id, materials) ->
            // A deselected question can hide a supplement. Leave its display gap unaddressable.
            val all = selected[id]?.originalRows()?.takeIf { it.size != materials.size }
            val ranges = all?.transcriptRows()?.mapNotNull { range ->
                byId[range.original.id]?.let { range.copy(original = it) }
            } ?: materials.transcriptRows()
            TranscriptScope(id, ranges)
        }
    }
    private val cardStatuses by lazy { cards.mapValues { (_, scope) -> lazy { scope.status(this) } } }
    fun statusFor(id: Uuid): MessageContextStatus? = rows[id]?.value ?: cardStatuses[id]?.value
    val statuses by lazy { rows.mapValues { it.value.value } }
    private fun status(message: UIMessage): MessageContextStatus {
        val items = units(message.id)
        val visible = items.filterNot { it.part is UIMessagePart.Reasoning }
        val texts = items.filter { it.part is UIMessagePart.Text }
        val covered = visible.filter { it.covered }
        val excluded = excluded(message.id)
        val summary = if (excluded) null else summary(message)
        val editable = message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) &&
            message.stopReason !in setOf(
                me.rerere.ai.ui.AssistantStopReason.RUNNING,
                me.rerere.ai.ui.AssistantStopReason.AWAITING_APPROVAL,
            ) &&
            message.parts.none { it.incomplete } && !message.hasUncommittedParts
        val parallel = items.mapNotNull { it.batch }.groupingBy { it }.eachCount()
        fun eligible(single: Boolean) = if (excluded) emptySet() else display(message).inspectToolPayloads(
            replay = null, messageIndex = 0, tail = message.id == modelBranch.lastOrNull()?.id,
            include = { facts.trimAllowed(items[it]) },
            allowFold = { (!single || parallel[items[it].batch] == 1) && limits[message.id]?.fold != false },
        ).steps.filter { it.changes }.mapTo(mutableSetOf()) { it.partIndex }
        val trimmable = eligible(single = true)
        val whole = if (parallel.values.any { it > 1 }) eligible(single = false) else trimmable
        val body = when {
            excluded -> "EXCLUDED"
            texts.isEmpty() -> "NONE"
            else -> texts.map { it.representation }.distinct().singleOrNull()?.name ?: "MIXED"
        }
        return MessageContextStatus(
            message.id, fingerprint(branchVersion + message.version()), body, !excluded && texts.any { it.pinned },
            !excluded && visible.any { it.temporary }, message.bodyText.isNotBlank(), editable,
            !excluded && editable && message.bodyText.isNotBlank() && texts.none { it.pinned || !it.part.metadata.orEmpty().keys.all { key -> key == "source" } } &&
                message.getTools().none { it.followingPartCount != 0 },
            visible.mapNotNull { unit ->
                val name = when (val part = unit.part) {
                    is UIMessagePart.Tool -> if (part.isSessionTool) return@mapNotNull null else part.toolName
                    is UIMessagePart.ServerTool -> part.toolName
                    else -> return@mapNotNull null
                }
                ToolContextStatus(unit.index, name, if (excluded) "EXCLUDED" else unit.representation.name,
                    unit.pinned && !excluded, unit.temporary && !excluded,
                    unit.index in trimmable, unit.tokens,
                    if (excluded || unit.withheld || unit.part.isDerivedReceipt) "" else message.historyRef(unit.index),
                    unit.part.executionFacts(),
                    rendition = when {
                        excluded || unit.representation != Representation.REFERENCE -> null
                        unit.messageId in indexedRows -> Presentation.COMPACT_INDEX.name
                        unit.folded -> Presentation.SHORT_RECORD.name
                        unit.part is UIMessagePart.ServerTool -> null
                        else -> Presentation.RESULT_REFERENCE.name
                    },
                    fallback = if (excluded) null else facts.fallback(unit))
            },
            covered.mapNotNull { last[it.messageId to it.index] }.maxByOrNull { order.getValue(it) }?.let { owner ->
                if (checkpoints[order.getValue(owner)].evidence == null) baseline?.id else owner
            },
            covered.mapNotNull { it.firstCoverage }.minByOrNull { order[it] ?: Int.MAX_VALUE },
            covered.size, visible.size, texts.sumOf { it.tokens }, summary?.let { estimateText(it.text).toInt() }, summary?.text,
            excluded, if (excluded) 0 else affectedHandoffs(message.id).size,
            origin = message.userOrigin, trimCount = whole.size,
        )
    }

    fun matches(conversation: Conversation): Boolean {
        if (conversation.contextState.copy(policy = state.policy) != state) return false
        if (original.firstOrNull()?.originalSite != null) {
            val nodes = conversation.messageNodes.take(nodeIds.size)
            return nodes.map { it.selectedId } == nodeIds && nodes.contextMaterials() == original
        }
        return original.indices.all { index ->
            val current = conversation.messageNodes.getOrNull(index)?.currentMessage
            val previous = original[index]
            current?.id == previous.id && current.role == previous.role && current.parts == previous.parts &&
                current.committedPartCount == previous.committedPartCount && current.stopReason == previous.stopReason &&
                current.executionSegments == previous.executionSegments && current.annotations == previous.annotations &&
                current.ignoreGoogleThoughtSignatures == previous.ignoreGoogleThoughtSignatures
        }
    }

    /** Generation may use a regeneration prefix; an idle operation must still own the full branch. */
    fun requireCurrent(conversation: Conversation, fullBranch: Boolean) {
        val changedTarget = idleTarget != null && idleTarget != conversation.maintenanceTarget
        if (fullBranch && (nodeIds.size != conversation.messageNodes.size || changedTarget) ||
            state.policy != conversation.contextState.policy || !matches(conversation)) {
            throw ContextStateException("STALE_MAINTENANCE", "会话、模型或维护策略已变化，请重新确认范围")
        }
    }

    fun trimmed(targets: List<TrimmableStepSize>, manual: Boolean = false, owner: Uuid? = null): ContextHistory {
        if (targets.isEmpty()) return this
        val refs = targets.map { target ->
            val unit = units(target.messageId)[target.partIndex]
            require(unit.part.callId == target.toolCallId && facts.trimAllowed(unit, target.compact))
            require(unit.representation != Representation.REFERENCE || target.foldCall)
            val previous = unit.intent
            // Only an independent manual trim claims the whole rejoined batch. An
            // automatic trim or a body summary cannot take over a sibling's choice.
            if (previous?.foldCall == true && !target.compact) {
                return@map if (manual && owner == null) previous.copy(manual = true, owner = null) else previous
            }
            val base = if (previous != null && !previous.foldCall &&
                (manual != previous.manual || owner != previous.owner)) {
                ResultChoice(previous.manual, previous.owner)
            } else previous?.resultChoice
            TrimmedOutput(unit.messageId, target.toolCallId, unit.index, target.bytes,
                byId.getValue(unit.messageId).blockVersion(unit.index), manual, owner,
                foldCall = target.foldCall, resultChoice = base, indexed = target.compact)
        }
        val updated = refs.mapTo(mutableSetOf()) { it.messageId to it.partIndex }
        val retained = state.trimmed.filterNotTo(mutableSetOf()) { (it.messageId to it.partIndex) in updated }
        return copy(state = state.copy(trimmed = retained + refs))
    }

    fun compacted(
        count: Int,
        summary: String,
        batch: CompletedBatch? = null,
        slices: List<CoveredSlice>? = null,
        automatic: Boolean = false,
        input: Int? = null,
        duration: Long? = null,
        offset: Int = start,
        retained: List<CoveredSlice> = emptyList(),
    ): ContextHistory {
        require(count in 0..branch.size - offset && summary.isNotBlank())
        val covered = branch.subList(offset, offset + count).map { CoveredMessage(it.id, it.parts.size) }
        val next = ContextCheckpoint(
            parentId = null, covered = covered, handoff = summary, batch = batch,
            automatic = automatic, createdAt = System.currentTimeMillis(), inputTokens = input,
            outputTokens = estimateText(summary).toInt(), durationMs = duration,
        )
        val replaced = slices ?: next.slices().mapNotNull { slice ->
            val indices = slice.parts.filter {
                slice.messageId !in state.excludedMessages && units(slice.messageId)[it].let { !it.hard && !it.covered }
            }
            if (indices.isEmpty()) null else slice.copy(parts = indices)
        }
        // A range can consist entirely of protected evidence (e.g. a remote tool mirror).
        if (replaced.isEmpty()) return this
        val evidence = buildList {
            batch?.let { cut ->
                val inputs = listOf(byId.getValue(cut.userId)) + batchRows(cut).filter { it.originalSite?.supplement == true }
                for (input in inputs) {
                    val parts = units(input.id).filterNot { it.covered }.map { it.index }
                    add(bindEvidence(CoveredSlice(input.id, parts)))
                }
            }
            retained.forEach { add(bindEvidence(it)) }
            replaced.forEach { add(bindEvidence(it)) }
        }
        val entry = next.copy(replaced = replaced, evidence = evidence.sortedBy { positions.getValue(it.messageId) })
        require(matchesStage(entry)) { "交接证据已失效" }
        return copy(state = state.copy(checkpoints = state.checkpoints + entry))
    }

    companion object {
        /** Regenerating an earlier reply must not expose future messages or the abandoned alternative. */
        fun recall(conversation: Conversation, regenerateNodeId: Uuid?, replyId: Uuid?): List<UIMessage> =
            conversation.contextState.modelHistory(recallBranch(conversation, regenerateNodeId, replyId))

        // Keep excluded positions for checkpoint cursor validation. ContextHistory.modelBranch filters
        // them before any model-facing access, just as recall() does for the exact history reader.
        internal fun recallBranch(conversation: Conversation, regenerateNodeId: Uuid?, replyId: Uuid?): List<UIMessage> {
            if (regenerateNodeId == null) return conversation.messageNodes.contextMaterials()
            val index = conversation.messageNodes.indexOfFirst { it.id == regenerateNodeId }
            if (index < 0) return emptyList()
            val selected = conversation.messageNodes[index].selectedId
            return conversation.messageNodes.take(index + if (selected == replyId) 1 else 0).contextMaterials()
        }
    }
}

/** Batch handoffs also receive the user question, although it is never replaced. */
private fun ContextCheckpoint.sources(): Sequence<Uuid> = sequence {
    evidence?.let { inputs ->
        for (input in inputs) yield(input.messageId)
        return@sequence
    }
    batch?.let { yield(it.userId) }
    if (replaced == null) {
        for (message in covered) yield(message.id)
        batch?.let { yield(it.replyId) }
    } else {
        for (slice in replaced) yield(slice.messageId)
    }
}

fun ContextCheckpoint.slices(): List<CoveredSlice> = replaced ?: buildList {
    for (source in covered) add(CoveredSlice(source.id, (0 until source.partCount).toList()))
    batch?.let { add(CoveredSlice(it.replyId, (0 until it.throughParts).toList())) }
}
