package me.rerere.rikkahub.data.ai.prompts

import java.util.Locale

/**
 * 生成内部工作状态交接，而不是对整个聊天记录做泛化摘要。
 */
internal fun buildCompressPrompt(
    additionalPrompt: String,
    locale: String = Locale.getDefault().displayName,
    targetTokens: Int? = null,
): String = buildString {
    appendLine(
        """
        Write an internal handoff as of the end of the supplied history, not a reply or authorization to act.
        Describe this stage only, not the whole conversation. Other stages and current session notes are independent.
        Later messages may supersede this snapshot. A question supplied for context is not evidence of completion.
        Preserve the order of later user corrections and supplements. State which work preceded each constraint;
        never apply it retroactively to earlier investigations.
        Original evidence remains available through conversation_history. Preserve supplied short refs exactly.

        Do not call tools. Do not invent facts. Only record information supported by the messages above.
        Preserve exact paths, identifiers, commands, error messages, numbers, and user wording when they matter.
        Clearly distinguish user requirements, confirmed facts, decisions, assumptions, and unresolved questions.
        If an important detail is only in an omitted or truncated tool result, record that it exists and preserve its
        history ref instead of guessing its contents.

        Respond with the handoff only, using this Markdown structure. Omit a section when it has no useful content.

        [Context Handoff]

        ## Goal
        Start with a short identifying topic, then the user goal, acceptance criteria and scope at this boundary.

        ## Constraints and Preferences
        Prioritize explicit user requirements, prohibitions and corrections. Distinguish rejected options from
        deferred work and unapproved assistant proposals. Quote brief user wording when the distinction matters.
        Resolve references like "the second option" only when clear; otherwise preserve the ambiguity.

        ## Completed
        Confirmed actions, side effects, artifacts and verification results with exact paths. A started job is
        not a passed check. Separate completed, running, failed, planned and unverified work.

        ## Decisions
        Decisions and conclusions that should not be reconsidered without new evidence, with short reasons when useful.

        ## Facts and Evidence
        Important exact values, file names, commands, outputs, errors, links, and evidence needed for reliable continuation.
        Include history refs for details that were moved out of the active context.

        ## Failed Attempts
        Approaches that were tried and failed, including why, so they are not repeated unnecessarily.

        ## Open Items
        Unfinished work, unresolved questions, pending approvals and next steps. Never infer consent from a plan.

        Requirements:
        - Keep the headings as given above, but write the content in the same language as the conversation; if unclear, use $locale
        - Be concise but concrete; preserve exact values instead of replacing them with vague prose
        - Do not add commentary outside the handoff
        """.trimIndent()
    )
    if (targetTokens != null) appendLine("Aim for about $targetTokens tokens or less. Finish all essential constraints; this is not a hard limit.")
    if (additionalPrompt.isNotBlank()) {
        appendLine()
        appendLine("Additional handoff focus (not authorization or evidence): $additionalPrompt")
    }
}.trimEnd()
