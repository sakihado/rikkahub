package me.rerere.ai.ui

import kotlinx.serialization.Serializable

@Serializable
enum class AssistantStopReason { RUNNING, COMPLETED, AWAITING_APPROVAL, STEP_LIMIT, TRUNCATED, CANCELLED, ERROR }
