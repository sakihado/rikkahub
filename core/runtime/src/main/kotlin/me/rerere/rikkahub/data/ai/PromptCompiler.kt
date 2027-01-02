package me.rerere.rikkahub.data.ai

import kotlinx.datetime.LocalDateTime
import kotlin.uuid.Uuid
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.requestNote
import me.rerere.ai.agent.withoutToolMirrors
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.ProjectedText
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.context.from
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentSnapshot
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.ai.transformers.dynamicPrompt
import me.rerere.rikkahub.data.ai.transformers.instructionPrompt
import me.rerere.rikkahub.data.ai.transformers.omitAttachments
import me.rerere.rikkahub.data.ai.transformers.staticPrompt

/** Discard non-local calls and folded payloads before inspecting a file, including nested tool output. */
internal fun List<UIMessage>.requestHistory(): List<UIMessage> = requestHistory(null)

internal fun List<UIMessage>.requestHistory(
    observe: ((UIMessage, Int, UIMessagePart) -> Unit)?,
): List<UIMessage> = omitAttachments(applyHistoryTrim(withoutToolMirrors(), observe))

/** Full compilation, never a mutable prefix. Only attachment work survives another pass of the planner. */
internal class PromptCompiler(
    val prompt: String,
    private val memory: String?,
    private val reminderMinutes: Int?,
    private val attachments: TurnAttachments,
) {
    /** Bind the same effective route, tool table, workspace and OCR results for every candidate. */
    fun preparation(
        provider: ProviderSetting,
        params: TextGenerationParams,
        workspace: WorkspaceEnvironmentSnapshot?,
        meter: RequestMeter,
        progress: (String) -> Unit = {},
    ): suspend (ContextProjection) -> PreparedModelRequest {
        val pass = attachments.Preparation()
        return { projection ->
            val step = compile(projection, params, workspace, pass, progress)
            step.measure(provider, trackPrefix = true, meter = meter)
        }
    }

    suspend fun compile(
        projection: ContextProjection,
        params: TextGenerationParams,
        workspace: WorkspaceEnvironmentSnapshot?,
        pass: TurnAttachments.Preparation = attachments.Preparation(),
        progress: (String) -> Unit = {},
    ): StepRequest {
        val visible = projection.render().requestHistory()
        val view = pass.project(visible, progress)
        val history = if (reminderMinutes == null) view.history else applyTimeReminder(view.history, reminderMinutes)
        val assembled = assembleChatInput(
            resolvedPrompt = prompt,
            memory = memory,
            toolPrompts = params.tools.map { it.systemPrompt(params.model, visible) },
            book = view.book,
            history = history,
            workspace = workspace,
        )
        val messages = assembled.withWorkspaceTail(workspace?.dynamicPrompt()).expandNotices()
        return StepRequest(messages, params)
    }
}

/** System, user-level workspace instructions, optional visual book, then visible history. Never expand data as a template. */
internal fun assembleChatInput(
    resolvedPrompt: String,
    memory: String?,
    toolPrompts: List<String>,
    book: UIMessage?,
    history: List<UIMessage>,
    workspace: WorkspaceEnvironmentSnapshot? = null,
): List<UIMessage> = buildList {
    val system = buildString {
        if (resolvedPrompt.isNotBlank()) append(resolvedPrompt)
        if (memory != null) appendLine().append(memory)
        for (prompt in toolPrompts.distinct()) if (prompt.isNotBlank()) appendLine().append(prompt)
        if (workspace != null) append("\n\n").append(workspace.staticPrompt())
    }
    if (system.isNotBlank()) {
        val origin = history.firstOrNull() ?: book
        add(origin?.requestNote("system", system, MessageRole.SYSTEM) ?: UIMessage(
            id = Uuid.fromLongs(0, 0), role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(system)),
            createdAt = LocalDateTime(1970, 1, 1, 0, 0), isSynthetic = true,
        ))
        workspace?.instructionPrompt()?.let { add(first().requestNote("workspace-instructions", it)) }
    }
    if (book != null) add(book)
    addAll(history)
}

/** One request-only note. Never turn an assistant prefill into a new user turn or split its signed batch. */
private fun List<UIMessage>.withWorkspaceTail(state: String?): List<UIMessage> {
    val last = lastOrNull() ?: return this
    if (state.isNullOrBlank()) return this
    val at = if (last.isPrefill()) lastIndex else size
    val note = last.requestNote("workspace", state).copy(
        parts = listOf(UIMessagePart.Text(state).from(ProjectedText.MOVING_NOTE)),
    )
    return toMutableList().apply { add(at, note) }
}

internal fun UIMessage.isPrefill(): Boolean {
    val part = parts.lastOrNull()
    return role == MessageRole.ASSISTANT && part !is UIMessagePart.Notice && !(part is UIMessagePart.Tool && (part.isExecuted || part.retired))
}
