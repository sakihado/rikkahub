package me.rerere.rikkahub.web

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ProjectDAO
import me.rerere.rikkahub.data.db.entity.ProjectEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.routes.directoryEvents
import me.rerere.rikkahub.web.routes.directoryFilter
import me.rerere.rikkahub.web.routes.eventStream
import me.rerere.rikkahub.web.routes.folderRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import kotlin.uuid.Uuid

class ProjectRoutesTest {
    @Test
    fun `all unfiled and explicit project are independent of the optional preset`() {
        val id = Uuid.random()
        val preset = Uuid.random()
        assertEquals(ProjectScope.All, directoryFilter(null, null).scope)
        assertEquals(ProjectScope.Unfiled, directoryFilter("none", null).scope)
        val both = directoryFilter(id.toString(), preset.toString())
        assertEquals(id, both.projectId)
        assertEquals(preset, both.assistantId)
        assertThrows(BadRequestException::class.java) { directoryFilter("bad", null) }
    }

    @Test(timeout = 45000)
    fun `global CRUD and SSE keep projects across assistant changes and invalidate other presets`() = runBlocking<Unit> {
        val first = Assistant(name = "one")
        val other = Assistant(name = "two")
        val settings = MutableStateFlow(Settings(assistantId = first.id, assistants = listOf(first, other)))
        val dao = MemoryProjects()
        val repo = ProjectRepository(dao)
        val legacyId = Uuid.random()
        val legacyWorkspace = Uuid.random().toString()
        dao.insert(
            ProjectEntity(
                id = legacyId.toString(),
                name = "work",
                sortIndex = 0,
                createAt = 10L,
                workspaceId = legacyWorkspace,
                defaultAssistantId = first.id.toString(),
                systemPrompt = "PRIVATE_PROJECT_PROMPT",
            )
        )
        val row = ConversationSummary(Uuid.random(), first.id, "old", false, Instant.EPOCH, Instant.EPOCH, null, "")
        val chats = MutableStateFlow(listOf(row))
        val busy = MutableStateFlow(false)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(SSE)
            installWebResponses()
            routing {
                folderRoutes(repo, { busy.value }, repo::delete)
                eventStream(settings, directoryEvents(chats, flowOf(emptySet()), repo))
            }
        }
        try {
            server.start(wait = false)
            val base = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            fun connect(path: String) = (URI("$base/$path").toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 10000
            }
            fun request(path: String, method: String, expected: Int, body: String? = null): String {
                val connection = connect(path)
                try {
                    connection.requestMethod = method
                    if (body != null) {
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    assertEquals(expected, connection.responseCode)
                    val stream = if (expected >= 400) connection.errorStream else connection.inputStream
                    return stream?.bufferedReader()?.use { it.readText() }.orEmpty().also {
                        assertFalse(it.contains("PRIVATE_PROJECT_PROMPT"))
                        assertFalse(it.contains(legacyWorkspace))
                    }
                } finally {
                    connection.disconnect()
                }
            }
            val before = request("folders", "GET", 200)
            val folderObj = JsonInstant.parseToJsonElement(before).jsonArray.single().jsonObject
            assertEquals(setOf("id", "name", "sortIndex", "createAt"), folderObj.keys)
            val events = connect("events")
            try {
                events.inputStream.bufferedReader().use { input ->
                    val frames = List(3) { input.frame() }.toMap()
                    assertEquals(setOf("settings", "folders", "conversation_list_invalidate"), frames.keys)
                    assertEquals("{\"folders\":$before}", frames.getValue("folders"))
                    settings.value = settings.value.copy(assistantId = other.id)
                    assertEquals("settings", input.frame().first)
                    assertEquals(before, request("folders", "GET", 200))
                    chats.value = listOf(row.copy(folderId = legacyId))
                    val (event, data) = input.frame()
                    assertEquals("conversation_list_invalidate", event)
                    assertFalse(data.contains("assistantId"))
                    request("folders/$legacyId/rename", "POST", 200, """{"name":"work-renamed"}""")
                    assertTrue(input.frame().second.contains("work-renamed"))
                    val preserved = checkNotNull(dao.getById(legacyId.toString()))
                    assertEquals("work-renamed", preserved.name)
                    assertEquals(legacyWorkspace, preserved.workspaceId)
                    assertEquals(first.id.toString(), preserved.defaultAssistantId)
                    assertEquals("PRIVATE_PROJECT_PROMPT", preserved.systemPrompt)
                    val afterLegacyRename = request("folders", "GET", 200)
                    request("folders", "POST", 400, """{"name":" "}""")
                    val created = request("folders", "POST", 201, """{"name":" shared "}""")
                    val id = JsonInstant.parseToJsonElement(created).jsonObject.getValue("id").jsonPrimitive.content
                    assertTrue(input.frame().second.contains(id))
                    request("folders/$id/rename", "POST", 200, """{"name":"renamed"}""")
                    assertTrue(input.frame().second.contains("renamed"))
                    busy.value = true
                    request("folders/$id", "DELETE", 409)
                    busy.value = false
                    request("folders/$id", "DELETE", 204)
                    assertEquals("{\"folders\":$afterLegacyRename}", input.frame().second)
                    request("folders/$id", "DELETE", 404)
                }
            } finally {
                events.disconnect()
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    private fun BufferedReader.frame(): Pair<String, String> {
        var event = ""
        var data = ""
        while (true) {
            val line = checkNotNull(readLine())
            assertFalse(line.contains("PRIVATE_PROJECT_PROMPT"))
            when {
                line.startsWith("event:") -> event = line.substringAfter(':').trim()
                line.startsWith("data:") -> data = line.substringAfter(':').trim()
                line.isEmpty() && event.isNotEmpty() -> return event to data
            }
        }
    }

    private class MemoryProjects : ProjectDAO {
        private val rows = MutableStateFlow(emptyList<ProjectEntity>())
        override fun observeAll() = rows
        override suspend fun getById(id: String) = rows.value.find { it.id == id }
        override suspend fun insert(project: ProjectEntity) { rows.value += project }
        override suspend fun rename(id: String, name: String): Int {
            var count = 0
            rows.value = rows.value.map {
                if (it.id == id) {
                    count++
                    it.copy(name = name)
                } else it
            }
            return count
        }
        override suspend fun unfileConversations(id: String) = Unit
        override suspend fun deleteById(id: String) { rows.value = rows.value.filterNot { it.id == id } }
    }
}
