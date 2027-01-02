package me.rerere.rikkahub.data.ai.subagent
import kotlin.uuid.Uuid

/** A click refers to one entry, not an arbitrary path supplied by a composable. */
data class SourceSelection(val parent: Uuid, val part: Int, val run: Uuid, val source: Int)

data class SourceLine(val number: Int, val text: String, val cited: Boolean)
