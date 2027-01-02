package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.Tool

/** Plan before the durable barrier, then check again after it. Keep answer/confirm policies intact. */
fun Tool.boundTo(binding: String, validate: suspend () -> Unit = {}, allowed: () -> Boolean): Tool = copy(
    executionScope = binding,
    approvalPolicy = { input ->
        if (!allowed()) Requirement.Reject("工具授权已变更，请重新发起")
        else approvalPolicy?.invoke(input) ?: if (needsApproval(input)) Requirement.Confirm else Requirement.Allow
    },
    execute = { input ->
        validate()
        check(allowed()) { "工具授权已变更，请重新发起" }
        execute(input)
    },
)
