package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.db.entity.capabilities
import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import me.rerere.rikkahub.data.db.entity.sshSettings
import me.rerere.rikkahub.data.db.entity.isSsh
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.LiveTurn
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.service.options
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.forCall
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.service.ConversationOptions
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.subagent.sourceRef
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.HistoryArchive
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.transformers.VisualTextPdfConverter
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceShellStatus
import kotlin.uuid.Uuid

internal fun buildVisualBookPageTool(context: Context) = Tool(
    name = "book_read_page",
    description = """
        Read exact plain text for 1 to ${VisualTextPdfConverter.MAX_PAGES_PER_TOOL_CALL} consecutive pages of a long book
        already attached as visual book pages (PDF or images), using its book_id and 1-indexed global page number (e.g. 120 for P.0120).
        Use ONLY when exact wording or a small detail needs verification; never scan or search pages in a loop.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("book_id", buildJsonObject {
                    put("type", "string")
                    put("description", "The 64-character book ID shown in the book attachment context")
                })
                put("page", buildJsonObject {
                    put("type", "integer")
                    put("description", "1-indexed start PDF page number, e.g. 120 for P.0120")
                })
                put("end_page", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Optional 1-indexed inclusive end page (at most page + ${VisualTextPdfConverter.MAX_PAGES_PER_TOOL_CALL - 1}) when a passage spans adjacent pages",
                    )
                })
            },
            required = listOf("book_id", "page"),
        )
    },
    isReadOnly = true,
    execute = { input ->
        val args = input.jsonObject
        val bookId = args["book_id"]?.jsonPrimitive?.contentOrNull
        val page = args["page"]?.jsonPrimitive?.intOrNull
        val endPage = args["end_page"]?.jsonPrimitive?.intOrNull
        val result = if (bookId == null || page == null) {
            "Both book_id and page are required."
        } else {
            VisualTextPdfConverter.readPages(context, bookId, page, endPage)
        }
        listOf(UIMessagePart.Text(result))
    },
)

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val files: me.rerere.rikkahub.data.files.FilesManager,
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val toolOutputStore: ToolOutputStore,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val backgroundShellManager: BackgroundShellManager,
) {
    internal val hostReady get() = localTools.backend.isPrivileged

    internal suspend fun options(
        inputs: LocalOptions,
        chat: Conversation,
        switchable: Boolean,
        executing: Boolean = false,
    ) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val config = checkNotNull(chat.config)
            val workspace = config.workspaceId?.let { workspaceRepository.getById(it.toString()) }
            val local = workspace?.type == me.rerere.workspace.WorkspaceType.LOCAL.name
            val ready = workspace?.shellStatus == WorkspaceShellStatus.READY.name
            if (executing && ready && local && config.workspaceHostAccess) localTools.ensureHostPrivilegeIfNeeded()
            val backend = localTools.backend
            val host = config.workspaceHostAccess && local && localTools.hostSupported && backend.isPrivileged
            val environment = ToolEnvironment(
                workspaceReady = ready && (local || workspace.isSsh()) && workspaceRepository.layoutOf(workspace, host) != null,
                workspaceKey = workspace?.accessKey(),
                localWorkspace = local, hostSupported = localTools.hostSupported,
                hostReady = backend.isPrivileged, rootAvailable = backend.supportsUid0,
                phoneAvailable = localTools.phoneAvailable,
                skills = if (executing && config.skills.isEmpty()) emptySet() else skillManager.listSkills().mapTo(hashSetOf()) { it.name },
                connectedServers = mcpManager.syncingStatus.value.filterValues { it == McpStatus.Connected }.keys,
            )
            chat.options(inputs, switchable, environment)
        }

    internal suspend fun createTools(
        resources: LocalResources,
        scope: LocalTurnScope,
        options: ConversationOptions,
        conversationId: Uuid,
        live: LiveTurn,
        currentHandoff: suspend () -> JsonObject,
        currentHistory: () -> Pair<ContextHistory, Uuid?>,
    ): List<Tool> {
        val exposed = options.exposed
        if (!exposed.functions) return emptyList()
        val choices = scope.choices
        val workspace = choices.workspaceId?.takeIf { exposed.workspace }?.let { workspaceRepository.getById(it.toString()) }
            ?.takeIf { it.accessKey() == options.environment.workspaceKey }
        val host = exposed.host
        val archive = HistoryArchive(toolOutputStore, conversationId)
        val tools = mutableListOf<Tool>()
        fun current() = live().let { (s, c) -> scope.requestCurrent(s, c) }
        fun workspaceCurrent() = live().let { (s, c) -> scope.isCurrent(s, c) && (!host || localTools.backend.isPrivileged) }
        fun register(tool: Tool, resource: String? = null, files: Boolean = false, allowed: () -> Boolean = { true }) {
            val wrapped = archive.wrap(tool)
            val checkGrant = { current() && allowed() }
            tools += if (files) wrapped.boundToWorkspace(scope, checkNotNull(workspace), host,
                { workspaceRepository.getById(it) }, checkGrant)
            else wrapped.boundTo(scope.toolBinding(tool.name, resource), allowed = checkGrant)
        }
        register(createConversationHistoryTool(ConversationHistoryReader(
            currentMessages = { currentHistory().first.modelBranch }, toolOutputStore = toolOutputStore, conversationId = conversationId,
        ), stages = { currentHistory().first }, onRead = { scope.research?.read(it) }, handoff = currentHandoff))
        register(scope.sessionState.definition(scope.toolBinding(SESSION_STATE), verifyArchive = { id, bytes ->
            toolOutputStore.withArchive(conversationId, id, bytes) { Unit }
        }, current = currentHistory))
        if (live().second.contextState.policy.canHandoff) {
            // Unlike a user-approved operation, an unexecuted request must not transfer to a new run.
            val run = scope.compaction.execution
            register(scope.compaction.definition(scope.toolBinding(REQUEST_COMPACTION, run), currentHistory), run) {
                live().second.contextState.policy.canHandoff
            }
        }
        if (exposed.memory) scope.memoryId?.let { memory ->
            buildMemoryTools(memoryRepository, memory).forEach { register(it, memory) }
        }
        if (exposed.history) scope.historyScope?.let { id ->
            createConversationTools(conversationRepository, id).forEach { tool ->
                register(tool, id.toString()) { scope.historyCurrent(live().first) }
            }
        }
        options.searchTools(resources).forEach { tool ->
            val service = checkNotNull(resources.search)
            register(tool, JsonInstant.encodeToString(service)) { live().let { (s, c) -> scope.searchCurrent(s, c) } }
        }
        for (option in exposed.local) {
            val shell = option == LocalToolOption.AndroidShell
            if (shell && workspace == null) continue
            fun allowed() = live().let { (s, c) ->
                scope.localCurrent(s, c, option) && (!shell || workspaceCurrent()) &&
                    (option != LocalToolOption.PhoneUse || localTools.phoneAvailable)
            }
            localTools.getTools(option, conversationId, archive) { current() && allowed() }.forEach {
                register(it, files = shell, allowed = ::allowed)
            }
        }
        if (workspace != null) workspaceRepository.layoutOf(workspace, host)?.let { layout ->
            val id = workspace.id
            val operations = WorkspaceOperations(
                size = { workspaceRepository.absoluteFileSize(id, it, host) },
                export = { path, out -> workspaceRepository.exportAbsoluteFile(id, path, out, host) },
                saveImage = { files.createChatFilesByByteArrays(listOf(it)).first().toString() },
                discover = { workspaceRepository.discover(workspace, it, ::workspaceCurrent) },
                write = { path, text, overwrite -> workspaceRepository.writeAbsoluteText(id, path, text, overwrite, host) },
                run = { command, cwd, timeout -> workspaceRepository.executeCommand(id, command, cwd, timeout, hostAccess = host) },
            )
            createWorkspaceTools(
                id, layout, workspace.capabilities(), !workspace.isSsh(), workspace.toolApprovalOverrides(), operations,
                scope.cwd, conversationId, backgroundShellManager, host,
                appContext = if (workspace.isSsh()) null else context, bindingIsCurrent = ::workspaceCurrent,
            ).forEach { register(it, files = true, allowed = ::workspaceCurrent) }
        }
        if (exposed.skills.isNotEmpty()) {
            createSkillTools(exposed.skills, skillManager.listSkills()) { name ->
                name in live().second.config?.skills.orEmpty()
            }.forEach { register(it) }
        }
        for (server in resources.servers) {
            val names = exposed.servers[server.id] ?: continue
            for (name in names) {
                val binding = server.forCall(name) ?: continue
                val tool = binding.commonOptions.tools.single()
                fun allowed() = live().let { (s, c) -> scope.serverCurrent(s, c, server.id, name) } &&
                    mcpManager.syncingStatus.value[server.id] == McpStatus.Connected
                register(Tool(
                    name = "mcp__${server.commonOptions.name}__$name",
                    description = tool.description ?: "",
                    parameters = { tool.inputSchema },
                    needsApproval = { tool.needsApproval },
                    execute = { mcpManager.callTool(server, name, it.jsonObject) { current() && allowed() } },
                ), JsonInstant.encodeToString(binding), allowed = ::allowed)
            }
        }
        if (exposed.book) register(buildVisualBookPageTool(context))
        return tools
    }
}

internal fun Tool.boundToWorkspace(
    scope: LocalTurnScope, workspace: WorkspaceEntity, host: Boolean,
    lookup: suspend (String) -> WorkspaceEntity?, allowed: () -> Boolean,
): Tool {
    val expected = workspace.accessKey(name)
    val key = JsonInstant.encodeToString(listOf(expected, scope.cwd, host.toString()))
    // Execution remains operation-specific. Only the historical material identity
    // is shared by file operations, and only within the same filesystem view.
    val tool = if (name == "workspace_read_file" || name in WorkspaceFileWriteToolNames) {
        copy(materialSource = workspace.fileSource(host))
    } else this
    return tool.boundTo(scope.toolBinding(name, key), validate = {
        check(lookup(workspace.id)?.accessKey(name) == expected) { "工作区已变化" }
    }, allowed = allowed)
}

/** Paths are absolute. Neither cwd, model, approval nor credentials identify a file.
 * sourceRef already covers workspace incarnation, root and storage mounts. */
private fun WorkspaceEntity.fileSource(host: Boolean): String? {
    val ssh = if (isSsh()) sshSettings() ?: return null else null
    val jump = ssh?.jumpHost
    return fingerprint(JsonInstant.encodeToString(listOf(
        sourceRef(), host.toString(), ssh?.host, ssh?.port?.toString(), ssh?.username, ssh?.remoteDir,
        ssh?.hostKey?.type, ssh?.hostKey?.key, jump?.host, jump?.port?.toString(), jump?.username,
        jump?.hostKey?.type, jump?.hostKey?.key,
    )))
}

/** Bind the resource and this operation's policy, not display metadata or unrelated confirmations. */
internal fun WorkspaceEntity.accessKey(tool: String? = null): String {
    val permission = when (tool) {
        "workspace_list_files", "workspace_search" -> "workspace_read_file"
        else -> tool
    }
    val approval = permission?.let { resolveWorkspaceToolApproval(it, toolApprovalOverrides()) }
    return fingerprint(JsonInstant.encodeToString(listOf(
        sourceRef(), sshConfig, shellCompatibilityMode.toString(), shellStatus, approval?.toString(),
    )))
}
