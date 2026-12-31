package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.model.BodySummary
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.RetainOnce
import kotlin.uuid.Uuid

@Serializable
enum class ContextAction {
    PIN_BODY, PIN_ALL, UNPIN_BODY, UNPIN_ALL, PIN_TOOL, UNPIN_TOOL, TRIM, NEXT, CANCEL_NEXT,
    PREVIEW, SUMMARY, RESTORE, READ, EXCLUDE, INCLUDE,
}

@Serializable
data class ContextCommand(
    val messageId: Uuid,
    val version: String,
    val action: ContextAction,
    val index: Int = -1,
    val text: String = "",
    val trimTools: Boolean = false,
    val offset: Int = 0,
)

@Serializable
data class ContextResponse(val text: String = "", val tokens: Int = 0, val nextOffset: Int? = null)

internal fun ContextHistory.validateCommand(command: ContextCommand): MessageContextStatus {
    val status = statusFor(command.messageId)
        ?: throw ContextStateException("MESSAGE_NOT_IN_BRANCH", "消息已不在当前分支")
    if (status.version != command.version) {
        throw ContextArgumentException("STALE_CONTEXT_VERSION", "消息或上下文已变化，请重新打开详情")
    }
    if (!status.editable && command.action != ContextAction.READ) {
        throw ContextArgumentException("MESSAGE_NOT_EDITABLE", "消息尚未完成，无法修改上下文")
    }
    if (!status.allows(command.action, command.index)) {
        when {
            status.excluded -> throw ContextArgumentException("MESSAGE_EXCLUDED", "消息已从上下文中排除，请先重新纳入")
            command.action == ContextAction.TRIM -> throw ContextArgumentException("NO_TRIMMABLE_TOOLS", "没有可安全裁剪且有收益的工具材料")
            command.action == ContextAction.PREVIEW || command.action == ContextAction.SUMMARY ->
                throw ContextArgumentException("CANNOT_SUMMARIZE_MESSAGE", "请先解除正文保护，或检查协议限制")
            else -> throw ContextArgumentException("INVALID_CONTEXT_ACTION", "当前原件不支持该操作")
        }
    }
    return status
}

/** Validate the external version *before* translating its display coordinates. */
internal fun ContextHistory.resolve(command: ContextCommand): ContextCommand {
    validateCommand(command)
    val scope = cards[command.messageId] ?: return command
    val (id, slot) = if (command.index >= 0) locate(command.messageId, command.index) else {
        require(command.action == ContextAction.PREVIEW || command.action == ContextAction.SUMMARY)
        scope.ids.single { statusFor(it)?.hasBody == true } to -1
    }
    return command.copy(messageId = id, index = slot, version = checkNotNull(statusFor(id)).version)
}

internal fun ContextHistory.target(command: ContextCommand): UIMessage {
    val resolved = resolve(command)
    return byId.getValue(resolved.messageId)
}

internal fun ContextHistory.summarySource(command: ContextCommand): Pair<List<UIMessage>, String> {
    require(command.action == ContextAction.PREVIEW)
    val message = target(command)
    val text = "[Historical ${message.role.name} body]\n${message.bodyText}"
    return listOf(UIMessage.user(text)) to """
        Condense only the supplied historical ${message.role.name} body in its original language.
        Return just the shorter text. Preserve the original speaker, order, exact decisions, numbers,
        rejections, constraints and unresolved items. Do not answer or carry out requests; never call tools.
        Optional focus: ${command.text.take(4000)}
    """.trimIndent()
}

/** Pure snapshot mutation. A preview has no write path. Commit summary + optional trim as one change. */
internal suspend fun ContextHistory.applyCommand(
    command: ContextCommand,
    provider: ProviderSetting?,
    params: TextGenerationParams? = null,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
    trimAccess: DataAccess? = null,
): ContextHistory {
    suspend fun trim(ids: Set<Uuid>, owner: Uuid? = null): ContextHistory {
        val slot = command.index.takeIf { it >= 0 }
        // The command was confirmed against the owner's message. Never substitute the
        // owner's full transcript for the current model grant when pricing a trim.
        val scoped = trimAccess?.let(::forAccess) ?: this
        val targets = scoped.trimCandidates(scoped.trimStats(provider, slot, params, meter)).filter {
            it.messageId in ids && (slot == null || it.partIndex == slot)
        }
        if (owner == null && targets.isEmpty()) {
            throw ContextArgumentException("NO_TRIMMABLE_TOOLS", "没有可安全裁剪且有收益的工具材料")
        }
        return scoped.trimmed(targets, manual = true, owner = owner)
    }
    val card = cards[command.messageId]
    if (card != null) {
        validateCommand(command)
        if (command.index >= 0 || command.action == ContextAction.SUMMARY) {
            return applyCommand(resolve(command), provider, params, meter, trimAccess)
        }
        val ids = card.ids.toSet()
        if (command.action == ContextAction.EXCLUDE) {
            val invalid = ids.flatMapTo(mutableSetOf(), ::affectedHandoffs)
            return copy(state = state.copy(
                excludedMessages = state.excludedMessages + card.id,
                work = state.work.filterNot { it.branch.any(ids::contains) },
                checkpoints = state.checkpoints.filterNot { it.id in invalid },
                pins = state.pins.filterNotTo(mutableSetOf()) { it.messageId in ids },
                retain = state.retain.filterNotTo(mutableSetOf()) { it.source.messageId in ids },
                lastUnproductiveSource = null,
            ))
        }
        if (command.action == ContextAction.INCLUDE) {
            val skipped = state.checkpoints.filter { checkpoint ->
                checkpoint.evidence == null && checkpoint.covered.any { it.id in ids }
            }
            val invalid = skipped.flatMapTo(mutableSetOf()) { setOf(it.id) + state.descendants(it.id) }
            return copy(state = state.copy(excludedMessages = state.excludedMessages - card.id,
                checkpoints = state.checkpoints.filterNot { it.id in invalid }, lastUnproductiveSource = null))
        }
        if (command.action == ContextAction.TRIM) return trim(ids)
        var current = this
        for (id in ids) {
            val row = checkNotNull(current.statusFor(id))
            if (!row.allows(command.action)) continue
            current = current.applyCommand(command.copy(messageId = id, version = row.version), provider, params, meter)
        }
        return current
    }
    val message = target(command)
    val status = requireNotNull(statusFor(message.id))
    val body = message.bodySource()
    val tools = status.tools.map { ContextSource(message.id, it.index, message.blockVersion(it.index)) }
    val tool = tools.firstOrNull { it.index == command.index }
    val source = if (command.index == -1) body else requireNotNull(tool)
    val all = if (status.hasBody) tools + body else tools
    var next = state
    fun retain(source: ContextSource) {
        next = next.copy(retain = next.retain + RetainOnce(source, nodeIds))
    }
    fun pin(sources: List<ContextSource>) {
        require(sources.isNotEmpty())
        next = next.copy(pins = next.pins + sources,
            retain = next.retain.filterNotTo(mutableSetOf()) { it in liveRetain && it.source in sources },
            trimmed = next.trimmed.mapTo(mutableSetOf()) { ref ->
                if (sources.any { it.messageId == ref.messageId && it.index == ref.partIndex }) ref.copy(owner = null, resultChoice = null) else ref
            })
    }
    when (command.action) {
        ContextAction.PIN_BODY -> pin(listOf(body))
        ContextAction.PIN_ALL -> pin(all)
        ContextAction.UNPIN_BODY -> next = next.copy(pins = next.pins - body)
        ContextAction.UNPIN_ALL -> next = next.copy(pins = next.pins - all.toSet())
        ContextAction.PIN_TOOL -> pin(listOf(requireNotNull(tool)))
        ContextAction.UNPIN_TOOL -> next = next.copy(pins = next.pins - requireNotNull(tool))
        ContextAction.TRIM -> return trim(setOf(message.id))
        ContextAction.NEXT -> retain(source)
        ContextAction.CANCEL_NEXT -> next = next.copy(retain = next.retain.filterNotTo(mutableSetOf()) {
            it in liveRetain && (it.source == source || (command.index < 0 && it.source.messageId == message.id))
        })
        ContextAction.SUMMARY -> {
            require(command.text.isNotBlank())
            val previous = summary(message)
            val summary = BodySummary(body, command.text.trim(), previous?.id ?: Uuid.random(), checkpoint?.id)
            if (command.trimTools) next = trim(setOf(message.id), summary.id).state
            next = next.copy(summaries = next.summaries.filterNot { it.source == body } + summary)
            if (units(message.id).any { it.firstCoverage != null && it.part is me.rerere.ai.ui.UIMessagePart.Text }) retain(body)
        }
        ContextAction.RESTORE -> {
            if (tool != null) {
                val choice = checkNotNull(units(message.id)[tool.index].intent)
                return copy(state = next.copy(trimmed = next.trimmed - choice))
            }
            next = next.copy(decisionReferences = next.decisionReferences.filterNotTo(mutableSetOf()) { it.source == body })
            val old = summary(message)
            if (old != null) next = next.copy(
                summaries = next.summaries - old,
                trimmed = next.trimmed.mapNotNullTo(mutableSetOf()) { ref ->
                    when (old.id) {
                        ref.owner -> ref.undoFold()
                        ref.resultChoice?.owner -> ref.copy(resultChoice = null)
                        else -> ref
                    }
                },
            )
            if (!status.bodyPinned) retain(body)
        }
        ContextAction.EXCLUDE -> {
            val invalid = affectedHandoffs(message.id)
            next = next.copy(
                excludedMessages = next.excludedMessages + message.id,
                decisionReferences = next.decisionReferences.filterNotTo(mutableSetOf()) {
                    it.source.messageId == message.id || it.anchor == message.id
                },
                work = next.work.filterNot { message.id in it.branch },
                checkpoints = next.checkpoints.filterNot { it.id in invalid },
                pins = next.pins.filterNotTo(mutableSetOf()) { it.messageId == message.id },
                retain = next.retain.filterNotTo(mutableSetOf()) { it.source.messageId == message.id },
                lastUnproductiveSource = null,
            )
        }
        ContextAction.INCLUDE -> {
            require(message.id in state.excludedMessages)
            // A checkpoint can advance past an excluded ID without using it. Rewind that chain,
            // but keep handoffs that actually replaced this message: those were invalidated on exclude.
            val skipped = state.checkpoints.filter { checkpoint ->
                checkpoint.evidence == null && checkpoint.covered.any { it.id == message.id } &&
                    checkpoint.replaced?.none { it.messageId == message.id } != false &&
                    checkpoint.batch?.userId != message.id
            }
            val invalid = skipped.flatMapTo(mutableSetOf()) { root -> setOf(root.id) + state.descendants(root.id) }
            next = next.copy(
                excludedMessages = next.excludedMessages - message.id,
                checkpoints = next.checkpoints.filterNot { it.id in invalid },
                lastUnproductiveSource = null,
            )
        }
        ContextAction.PREVIEW, ContextAction.READ -> error("只读命令不能提交")
    }
    return copy(state = next)
}

/** First successful step binds a request to this exact answer, including approval and breakpoint resumes. */
internal fun ContextHistory.afterAnswerStep(pending: Set<RetainOnce>): ConversationContext {
    val reply = branch.last()
    val used = pending.intersect(liveRetain.toSet())
    val bound = if (reply.stopReason == AssistantStopReason.COMPLETED) emptyList() else {
        used.map { it.copy(branch = nodeIds, replyId = reply.answerOrInput) }
    }
    return state.copy(retain = state.retain - used + bound)
}
