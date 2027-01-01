package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.model.PendingSupplement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.ai.context.HandoffRange
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenancePreview
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import kotlin.uuid.Uuid

internal sealed class ConversationRejected(message: String) : RuntimeException(message) {
    class Missing(message: String) : ConversationRejected(message)
    class Stale(message: String) : ConversationRejected(message)
    class Invalid(message: String) : ConversationRejected(message)
}

/** Domain commands. Clients supply a conversation separately; no command can redirect its target. */
sealed interface ConversationAction {
    // Only already-authorized diagnostic sends may occupy the in-memory slot synchronously.
    // An ordinary Send requires perform(): a receipt must wait for the durable write.
    sealed interface Immediate : ConversationAction
    sealed interface Control : Immediate
    data class Send(
        val parts: List<UIMessagePart>, val answer: Boolean = true,
        // Creation defaults are consumed only for a missing conversation, never on dequeue.
        val assistantId: Uuid? = null, val projectId: Uuid? = null,
        val searchOnly: Boolean = false,
    ) : Immediate
    data class Supplement(
        val target: SupplementTarget,
        val parts: List<UIMessagePart>?,
        val previous: PendingSupplement? = null,
        // Explicit recall retains the input in the tray; ordinary withdrawal discards it.
        val recall: Boolean = false,
    ) : ConversationAction
    data class Regenerate(val messageId: Uuid, val expectedScope: String) : Control
    data class Continue(val messageId: Uuid) : Control
    data class RemoveQueued(val itemId: Uuid) : ConversationAction
    data class EditQueued(val itemId: Uuid, val parts: List<UIMessagePart>) : ConversationAction
    data object ResumeQueue : Control
    data object Stop : ConversationAction
    data class Edit(
        val messageId: Uuid,
        val parts: List<UIMessagePart>,
        // A lossy external projection was matched against this server-side original.
        val expected: UIMessage? = null,
        val version: String? = null,
    ) : ConversationAction
    data class Delete(val messageId: Uuid, val expectedScope: String) : ConversationAction
    data class Fork(val messageId: Uuid, val expectedPrefix: String) : ConversationAction
    data class Select(val nodeId: Uuid, val index: Int, val version: String? = null) : ConversationAction
    data class SetTitle(val title: String) : ConversationAction
    data class SetArchived(val archived: Boolean) : ConversationAction
    data object DeleteArchived : ConversationAction
    data class SetPrompt(val text: String?) : ConversationAction
    data class SetSupplementalPrompt(val text: String?) : ConversationAction
    data class Configure(
        val modelId: Uuid? = null,
        val reasoning: ReasoningLevel? = null,
        val web: Boolean? = null,
        val builtIn: Boolean? = null,
        val searchService: Uuid? = null,
        val quick: Choice.Quick? = null,
        val server: Choice.Server? = null,
    ) : Choice
    data class Search(val web: Boolean?, val builtIn: Boolean?) : Choice
    data object RetainDraft : ConversationAction
    data object Options : ConversationAction
    data class PreviewPreset(val id: Uuid) : ConversationAction
    data class ApplyPreset(val preview: PresetPreview) : ConversationAction
    data class Context(val command: ContextCommand) : ConversationAction
    data class Agreement(val text: String, val locked: Boolean, val version: String) : ConversationAction
    data class Policy(val policy: ConversationContextPolicy, val fields: Set<String>) : ConversationAction {
        init {
            require(fields.isNotEmpty() && fields.all { field ->
                when (field) {
                    "enabled", "allowHandoff", "targetPercent", "expansionPercent" -> true
                    "triggerTokens" -> policy.triggerTokens == 0 || policy.triggerTokens in 1000..2_000_000
                    "keepRecentAgentSteps" -> policy.keepRecentAgentSteps in 0..1000
                    "strictInputTokens" -> policy.strictInputTokens?.let { it > 0 } != false
                    else -> false
                }
            }) { "Invalid maintenance policy" }
        }

        companion object {
            // The caller must filter its allowed keys first. Decoding a patch with defaults
            // does not make those defaults explicit edits (including old enable-only clients).
            internal fun decode(fields: JsonObject): Policy = Policy(
                kotlinx.serialization.json.Json.decodeFromJsonElement(ConversationContextPolicy.serializer(), fields),
                fields.keys.toSet(),
            )
        }

        val preserveStrict get() = "strictInputTokens" !in fields

        // Only the fields explicitly edited by this client, never a stale copy of the sheet.
        internal fun applyTo(current: ConversationContextPolicy) = current.copy(
            enabled = if ("enabled" in fields) policy.enabled else current.enabled,
            allowHandoff = if ("allowHandoff" in fields) policy.allowHandoff else current.allowHandoff,
            triggerTokens = if ("triggerTokens" in fields) policy.triggerTokens else current.triggerTokens,
            targetPercent = if ("targetPercent" in fields) policy.targetPercent else current.targetPercent,
            expansionPercent = if ("expansionPercent" in fields) policy.expansionPercent else current.expansionPercent,
            keepRecentAgentSteps = if ("keepRecentAgentSteps" in fields) policy.keepRecentAgentSteps else current.keepRecentAgentSteps,
            strictInputTokens = if (preserveStrict) current.strictInputTokens else policy.strictInputTokens,
        )
    }
    data class Revise(val checkpoint: Uuid, val text: String?, val version: String) : ConversationAction
    data class PreviewMaintenance(val options: MaintenanceOptions) : ConversationAction
    data class Maintain(val options: MaintenanceOptions, val version: String, val confirmModel: Boolean = false) : ConversationAction
    data class Trim(val keep: Int, val version: String? = null) : ConversationAction
    data class Compress(
        val instructions: String,
        val keep: Int,
        val version: String? = null,
        val range: HandoffRange? = null,
    ) : ConversationAction
    data class CompactAttachments(val keep: Int, val version: String? = null) : ConversationAction
    data class RestoreAttachment(val messageId: Uuid, val index: Int, val version: String? = null) : ConversationAction
    data class IgnoreSignatures(val messageId: Uuid, val ignored: Boolean) : ConversationAction
    data object DumpRequest : ConversationAction
}

/** True when an action must always be approved manually one shot on device, ignoring active leases. */
internal val ConversationAction.requiresManualSingleApproval: Boolean
    get() = this is ConversationAction.DumpRequest

/** What was committed for the requested queue operation, not whether it started a job.
 * Removing a personal row to accept a delegated edit does NOT persist the replacement. */
enum class QueueReceipt(val persisted: Boolean) {
    ACCEPTED(true), PAUSED(true), REMOVED(true), TRANSIENT(false),
}

data class ActionResult(
    val context: ContextResponse? = null,
    val maintenance: MaintenancePreview? = null,
    val fork: Conversation? = null,
    val dump: JsonObject? = null,
    val preset: PresetPreview? = null,
    val options: ConversationOptions? = null,
    val execution: RunningExecution? = null,
    val queue: QueueReceipt? = null,
)
