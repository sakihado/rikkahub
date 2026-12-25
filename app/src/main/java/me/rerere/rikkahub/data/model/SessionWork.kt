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
)
