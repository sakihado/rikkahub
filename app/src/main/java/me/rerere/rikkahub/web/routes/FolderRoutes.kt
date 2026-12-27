package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.CreateFolderRequest
import me.rerere.rikkahub.web.dto.RenameFolderRequest
import me.rerere.rikkahub.web.dto.toDto
import kotlin.uuid.Uuid

/** Global folder directory endpoints. Renaming updates only the name and preserves legacy columns. */
internal fun Route.folderRoutes(
    projectRepo: ProjectRepository,
    hasGenerating: (Uuid) -> Boolean,
    deleteProject: suspend (Uuid) -> Unit,
) {
    route("/folders") {
        get {
            call.respond(projectRepo.projects.first().map { it.toDto() })
        }

        post {
            val name = call.receive<CreateFolderRequest>().name.trim()
            if (name.isEmpty()) throw BadRequestException("Folder name must not be blank")
            val project = Project(name = name)
            projectRepo.create(project)
            call.respond(HttpStatusCode.Created, project.toDto())
        }

        // POST /api/folders/{id}/rename - Rename a folder
        post("/{id}/rename") {
            val uuid = call.parameters["id"].toUuid("folder id")
            val request = call.receive<RenameFolderRequest>()
            val name = request.name.trim()
            if (name.isEmpty()) {
                throw BadRequestException("Folder name must not be blank")
            }

            if (!projectRepo.rename(uuid, name)) throw NotFoundException("Folder not found")
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // DELETE /api/folders/{id} - Delete a folder (conversations are kept, just unfiled)
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("folder id")
            projectRepo.getById(uuid) ?: throw NotFoundException("Folder not found")

            // Refuse to delete while a conversation inside is still generating
            if (hasGenerating(uuid)) {
                throw ConflictException("Folder has a generating conversation")
            }

            deleteProject(uuid)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
