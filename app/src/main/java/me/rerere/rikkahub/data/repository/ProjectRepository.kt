package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.db.dao.ProjectDAO
import me.rerere.rikkahub.data.db.entity.ProjectEntity
import me.rerere.rikkahub.data.model.Project
import java.time.Instant
import kotlin.uuid.Uuid

class ProjectRepository(private val dao: ProjectDAO) {
    val projects: Flow<List<Project>> = dao.observeAll().map { rows -> rows.map { it.toProject() } }

    suspend fun getById(id: Uuid): Project? = dao.getById(id.toString())?.toProject()

    suspend fun create(project: Project) = dao.insert(project.toEntity())

    suspend fun update(project: Project) = dao.update(project.toEntity())

    suspend fun rename(id: Uuid, name: String): Boolean = dao.rename(id.toString(), name.trim()) != 0

    // Only the metadata controller may delete: active sessions must be unfiled first.
    internal suspend fun delete(id: Uuid) = dao.delete(id.toString())
}

private fun ProjectEntity.toProject() = Project(
    id = Uuid.parse(id),
    name = name,
    sortIndex = sortIndex,
    createAt = Instant.ofEpochMilli(createAt),
    workspaceId = workspaceId?.let(Uuid::parse),
    defaultAssistantId = defaultAssistantId?.let(Uuid::parse),
    systemPrompt = systemPrompt,
)

private fun Project.toEntity() = ProjectEntity(
    id = id.toString(),
    name = name.trim(),
    sortIndex = sortIndex,
    createAt = createAt.toEpochMilli(),
    workspaceId = workspaceId?.toString(),
    defaultAssistantId = defaultAssistantId?.toString(),
    systemPrompt = systemPrompt?.takeIf { it.isNotBlank() },
)
