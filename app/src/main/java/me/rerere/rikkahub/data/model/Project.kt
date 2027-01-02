package me.rerere.rikkahub.data.model

import java.time.Instant
import kotlin.uuid.Uuid

/** Folders only organize conversations and choose where a new draft is filed. */
data class Project(
    val id: Uuid = Uuid.random(),
    val name: String,
    val sortIndex: Int = 0,
    val createAt: Instant = Instant.now(),
)
