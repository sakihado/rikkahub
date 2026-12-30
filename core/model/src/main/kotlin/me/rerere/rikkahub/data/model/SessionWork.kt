package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** User-authored, not derived from the transcript. Empty text explicitly clears an inherited note. */
@Serializable
data class SessionAgreement(val branch: List<Uuid>, val text: String, val locked: Boolean)

/** A change is anchored to the committed prefix through its own result, not the growing reply's tail. */
@Serializable
data class WorkChange(
    val branch: List<Uuid>,
    val throughParts: Int,
    val version: String,
    val patch: WorkPatch,
)

/** Null means unchanged; an empty string clears that field. References are canonical evidence aliases. */
@Serializable
data class WorkPatch(
    val goal: String? = null,
    val progress: String? = null,
    val confirmed: String? = null,
    val source: String? = null,
    val proposed: String? = null,
    val open: String? = null,
    val activate: String? = null,
    val release: String? = null,
    val endPhase: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val decision: WorkDecision? = null,
    // Agent judgement only. Canonical tool aliases, bound to the same committed prefix as the note.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val processed: List<String> = emptyList(),
)

/** One operation on a task decision. The enclosing WorkChange binds its sources and branch.
 * A revision retires one earlier id; never infer this relationship from similar text. */
@Serializable
data class WorkDecision(
    val id: String,
    val status: Status,
    val target: String? = null,
    val text: String,
    val scope: String? = null,
    val source: String? = null,
    val basis: String? = null,
) {
    enum class Status { ACTIVE, REVOKED, EXPIRED }
}
