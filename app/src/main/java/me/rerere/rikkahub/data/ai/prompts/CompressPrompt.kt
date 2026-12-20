package me.rerere.rikkahub.data.ai.prompts

/**
 * 生成内部工作状态交接，而不是对整个聊天记录做泛化摘要。
 */
internal fun buildCompressPrompt(
    additionalPrompt: String,
    locale: String,
    midTurn: Boolean = false,
): String = buildString {
    appendLine(
        """
        Write an internal context handoff for continuing the current task. This is not a reply to the user.
        The handoff will replace the older active context, while the original conversation remains available through
        the conversation_history tool when exact details are needed.

        Do not call tools. Do not invent facts. Only record information supported by the messages above.
        Preserve exact paths, identifiers, commands, error messages, numbers, and user wording when they matter.
        Clearly distinguish user requirements, confirmed facts, decisions, assumptions, and unresolved questions.
        If an important detail is only in an omitted or truncated tool result, record that it exists and preserve its
        history ref instead of guessing its contents.

        Respond with the handoff only, using this Markdown structure. Omit a section when it has no useful content.

        [Context Handoff]

        ## Goal
        The current user goal and acceptance criteria.

        ## Constraints and Preferences
        User requirements, limits, preferences, and corrections that must remain active.

        ## Completed
        Work that is actually finished, including important artifacts and exact paths.

        ## Decisions
        Decisions and conclusions that should not be reconsidered without new evidence, with short reasons when useful.

        ## Facts and Evidence
        Important exact values, file names, commands, outputs, errors, links, and evidence needed for reliable continuation.
        Include history refs for details that were moved out of the active context.

        ## Failed Attempts
        Approaches that were tried and failed, including why, so they are not repeated unnecessarily.

        ## Open Items
        Unfinished work, unresolved questions, and the next concrete action.

        Requirements:
        - Keep the headings as given above, but write the content in the same language as the conversation; if unclear, use $locale
        - Be concise but concrete; preserve exact values instead of replacing them with vague prose
        - Do not add commentary outside the handoff
        """.trimIndent()
    )
    if (midTurn) {
        appendLine()
        appendLine(
            """
            This handoff is being generated in the middle of the latest agent run because the context is almost full.
            State exactly which tool/model steps already completed, which work remains, and the immediate next action.
            The model will continue automatically after this handoff without asking the user to repeat anything.
            """.trimIndent()
        )
    }
    if (additionalPrompt.isNotBlank()) {
        appendLine()
        appendLine("Additional instructions from user: $additionalPrompt")
    }
}.trimEnd()
