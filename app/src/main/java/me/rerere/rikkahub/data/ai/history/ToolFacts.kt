package me.rerere.rikkahub.data.ai.history

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart

internal fun UIMessagePart.executionState(): String = when (this) {
    is UIMessagePart.ServerTool -> if (isFinished) status.name else "UNKNOWN"
    is UIMessagePart.Tool -> when {
        outcomeUnknown || isInterrupted -> "UNKNOWN"
        !isLocallyOwned -> "MIRROR"
        approvalState is ToolApprovalState.Denied -> "DENIED"
        approvalState == ToolApprovalState.Pending -> "PENDING"
        !isExecuted -> "UNFINISHED"
        else -> "RETURNED"
    }
    else -> error("Not a tool")
}
