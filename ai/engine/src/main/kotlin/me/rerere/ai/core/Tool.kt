package me.rerere.ai.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.DelegationPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** An explicit negative receipt. Only supply a model-safe hint, never a backend exception or request. */
class ToolFailure(val hint: String) : IllegalArgumentException(hint)

/** Only for validation, preparation and reads. Never wrap a write or its receipt processing. */
inline fun <T> beforeToolEffect(hint: String, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: ToolFailure) {
    throw e
} catch (_: Exception) {
    throw ToolFailure(hint)
}

@Serializable
data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
    val isReadOnly: Boolean = false,
    // Optional richer policy; hard rejections are rechecked even for an already approved call.
    val approvalPolicy: ((JsonElement) -> ApprovalGate.Requirement)? = null,
    // Scheduling is opt-in per invocation, independent of replay safety and authorization.
    val parallelRead: ((JsonElement) -> Boolean)? = null,
    @kotlinx.serialization.Transient val delegation: DelegationPolicy? = null,
    /** Opaque local binding. Not part of the provider schema. */
    @kotlinx.serialization.Transient val executionScope: String? = null,
    /** Opaque origin for history projection only. Never authorizes execution. */
    @kotlinx.serialization.Transient val materialSource: String? = null,
    val execute: suspend (JsonElement) -> List<UIMessagePart>
)

@Serializable
sealed class InputSchema {
    @Serializable
    @SerialName("object")
    data class Obj(
        val properties: JsonObject,
        val required: List<String>? = null,
    ) : InputSchema()
}
