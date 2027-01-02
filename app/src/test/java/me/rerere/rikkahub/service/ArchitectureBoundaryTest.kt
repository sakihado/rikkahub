package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

class ArchitectureBoundaryTest {
    private val runtime = File("../core/runtime/src/main/kotlin/me/rerere/rikkahub")

    @Test fun `kernel is wired once and has no Android service or repository imports`() {
        val app = File("src/main/java/me/rerere/rikkahub")
        for (name in listOf("ChatService", "ConversationSession", "TurnEngine", "SessionContext", "ConversationTurnCoordinator")) {
            assertTrue(runtime.resolve("service/$name.kt").isFile)
            assertTrue(!app.resolve("service/$name.kt").exists())
        }
        val forbidden = Regex("""^import (android\.|androidx\.|org\.koin|me\.rerere\.rikkahub\.(ui\.|data\.(db|repository|datastore)\.))""")
        runtime.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            assertTrue(file.path, file.readLines().none { forbidden.containsMatchIn(it) })
        }
    }

    @Test fun `request preparation has no device services or session writer`() {
        for (path in listOf("data/ai/ChatRequestFactory", "data/ai/UsageRecorder", "service/MainContext")) {
            val source = runtime.resolve("$path.kt").readText()
            for (concrete in listOf("android.", "ConversationSession", "ContextJournal", "ProviderManager", "Repository", "DAO", "FilesManager")) {
                assertTrue("$path depends on $concrete", concrete !in source)
            }
        }
    }

    @Test fun `tool implementations use only bound operations and runtime contracts`() {
        val dir = File("../capabilities/src/main/java")
        val sources = dir.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(sources.any { it.name == "WorkspaceTools.kt" })
        val forbidden = Regex("""^import (org\.koin|androidx\.room|me\.rerere\.rikkahub\.(data\.(db|repository|datastore)|service\.(ConversationSession|ChatService)))""")
        for (file in sources) assertTrue(file.path, file.readLines().none { forbidden.containsMatchIn(it) })
    }

    @Test fun `device grants and channel flags stay out of runtime decisions`() {
        val root = File("src/main/java/me/rerere/rikkahub")
        for (path in listOf("service/ChatService", "service/ConversationMetadataController", "service/ConversationOptions",
            "data/ai/context/LocalTurnScope", "data/ai/tools/ChatToolFactory")) {
            val text = (if (path.endsWith("ChatToolFactory")) root else runtime).resolve("$path.kt").readText()
            assertTrue(path, "HostPrivilegeManager" !in text && "IS_PLAY_STORE" !in text)
        }
        assertTrue("ChatService" !in root.resolve("data/ai/tools/local/LocalTools.kt").readText())
    }

    @Test fun `execution and authorization do not import the settings catalogue or preset`() {
        val root = File("src/main/java/me/rerere/rikkahub")
        val forbidden = Regex("""^import me\.rerere\.rikkahub\.data\.(datastore\.|model\.(Assistant$|getAssistantOf|getStoredAssistantOf))""")
        for (name in listOf(
            "data/ai/ChatRequestFactory", "data/ai/context/LocalTurnScope", "data/ai/tools/ChatToolFactory",
            "data/ai/subagent/DelegationBinding", "service/ConversationOptions", "service/ReplyContinuation",
            "service/DebugActions", "service/DebugApproval", "service/DebugRead", "service/CrossSessionCoordinator",
            "service/CollaborationView", "service/SessionCollaboration", "service/CollaborationGrant", "service/CollaborationHistory", "service/CollaborationShell",
        )) {
            val imports = (if (name.endsWith("ChatToolFactory")) root else runtime).resolve("$name.kt").readLines().filter { forbidden.containsMatchIn(it) }
            assertTrue("$name must take resolved inputs, not $imports", imports.isEmpty())
        }
    }

    @Test
    fun `conversation commands and diagnostic reads must not import HTTP or web DTOs`() {
        val service = runtime.resolve("service")
        for (name in listOf("ChatService", "ConversationAction", "DebugRead", "ConversationStream",
            "PublicOptions", "ConversationTurnCoordinator", "DatabaseConversationStore")) {
            val directory = if (name == "DatabaseConversationStore") {
                File("../core/storage/src/main/java/me/rerere/rikkahub/service")
            } else service
            val code = directory.resolve("$name.kt").readText()
            assertTrue("$name depends on the HTTP adapter", "me.rerere.rikkahub.web." !in code && "io.ktor.server." !in code)
        }
    }

    @Test
    fun `released Room schemas are append only`() {
        // Freeze the published prefix, not the directory: a new migration may add a new version.
        val directory = File("../core/storage/schemas/me.rerere.rikkahub.data.db.AppDatabase")
        val digest = MessageDigest.getInstance("SHA-256")
        for (version in 1..43) {
            val schema = directory.resolve("$version.json")
            assertTrue("Missing $schema", schema.isFile)
            digest.update(schema.readBytes())
            digest.update(0.toByte())
        }
        assertEquals(
            "Room 1..43 changed. Restore the released JSON and add a migration instead.",
            "46def321e93ab827e833cff1fd6e6a7566402331adc32e15d1bbbb7a88c4a74f",
            HexFormat.of().formatHex(digest.digest()),
        )
    }

    @Test
    fun `local and ACP turn adapters do not import persistence`() {
        val protocol = File("../acp/src/main/java").walkTopDown().filter { it.extension == "kt" }
        for (file in protocol) {
            val text = file.readText()
            for (type in listOf("ConversationSession", "ConversationStore", "ChatService", ".data.db.", ".data.repository.")) {
                assertTrue(file.path, type !in text)
            }
        }
        // The host may resolve a workspace. The two protocol adapters only emit TurnEvents.
        val service = runtime.resolve("service")
        val forbidden = Regex(
            """^import\s+(androidx\.room\.|me\.rerere\.rikkahub\.data\.(db|repository)\.)""",
        )
        for (path in listOf("LocalModelBackendAdapter.kt", "acp/AcpBackend.kt")) {
            val adapter = if (path.startsWith("acp/")) File("../acp/src/main/java/me/rerere/rikkahub/service") else service
            val imports = adapter.resolve(path).readLines().filter { forbidden.containsMatchIn(it.trimStart()) }
            assertTrue("$path must use the host for persistence: $imports", imports.isEmpty())
        }
    }

    @Test
    fun `context layer and control sheet route measurement through RequestMeter`() {
        val root = File("src/main/java/me/rerere/rikkahub")
        val forbiddenContext = Regex(
            """^import\s+(me\.rerere\.ai\.(provider\.providers\.|util\.(AndroidRequestFiles|replayTarget|mediaRevision|estimateRequestBytes|inspectHistoryTrim|listAttachments))|me\.rerere\.rikkahub\.data\.ai\.AppRequestMeter|java\.io\.File|java\.net\.URI)\b""",
        )
        val contextDir = runtime.resolve("data/ai/context")
        val contextFiles = contextDir.listFiles { f -> f.isFile && f.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected context files in $contextDir", contextFiles.isNotEmpty())
        for (file in contextFiles) {
            val engineImports = setOf("estimateRequestBytes", "inspectHistoryTrim", "listAttachments")
            val imports = file.readLines().filter { line ->
                forbiddenContext.containsMatchIn(line.trimStart()) &&
                    !(file.name == "RequestMeter.kt" && line.substringAfterLast('.') in engineImports)
            }
            assertTrue("${file.name} must measure through RequestMeter, not $imports", imports.isEmpty())
        }
        val forbiddenSheet = Regex(
            """^import\s+me\.rerere\.ai\.util\.(AndroidRequestFiles|replayTarget|estimateRequestBytes)\b""",
        )
        val sheet = root.resolve("ui/components/ai/ChatControlSheet.kt")
        val sheetImports = sheet.readLines().filter { forbiddenSheet.containsMatchIn(it.trimStart()) }
        assertTrue("ChatControlSheet.kt must use injected RequestMeter, not $sheetImports", sheetImports.isEmpty())
    }
}
