package me.rerere.rikkahub.data.model

import java.time.Instant
import kotlin.uuid.Uuid

/** Directory rows never masquerade as conversations or carry mutable session content. */
data class ConversationSummary(
    val id: Uuid,
    val assistantId: Uuid,
    val title: String,
    val isPinned: Boolean,
    val createAt: Instant,
    val updateAt: Instant,
    val folderId: Uuid?,
    val preview: String,
)

sealed interface ProjectScope {
    data object All : ProjectScope
    data object Unfiled : ProjectScope
    data class InProject(val id: Uuid) : ProjectScope
}

data class ConversationFilter(
    val scope: ProjectScope = ProjectScope.All,
    val assistantId: Uuid? = null,
) {
    val projectId: Uuid? get() = (scope as? ProjectScope.InProject)?.id

    // Only the database uses an empty string for unfiled. Null means no predicate.
    internal val folderKey: String? get() = when (scope) {
        ProjectScope.All -> null
        ProjectScope.Unfiled -> ""
        is ProjectScope.InProject -> scope.id.toString()
    }
}
