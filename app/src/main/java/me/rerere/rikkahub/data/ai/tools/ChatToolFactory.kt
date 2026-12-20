package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleBuiltInToolCompatMode
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.transformers.VisualTextPdfConverter
import me.rerere.rikkahub.data.ai.transformers.shouldUseVisualTextPdf
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceShellStatus
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web", "conversation_history", "ask_user")

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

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

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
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
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        workspaceCwd: String? = null,
        workspaceHostAccess: Boolean = false,
        currentMessages: () -> List<UIMessage>,
        providerSetting: ProviderSetting? = null,
    ): List<Tool> {
        val workspaceTools =
            createWorkspaceToolsIfReady(assistant.workspaceId?.toString(), workspaceCwd, conversationId, workspaceHostAccess)
        val useExternalSearch = shouldUseExternalWebSearch(assistant, model)
        val tools = buildList {
            // Always register this tool because auto trim/compression can happen after the AgentLoop starts.
            // Rebuilding the tool set mid-loop would make the request prefix unstable and is harder to resume.
            add(
                createConversationHistoryTool(
                    ConversationHistoryReader(
                        currentMessages = currentMessages,
                        toolOutputStore = toolOutputStore,
                        conversationId = conversationId,
                    )
                )
            )
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (useExternalSearch) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(assistant.localTools, conversationId))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            addAll(workspaceTools)
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = skillManager.listSkills(),
                    )
                )
            }

            val mcpTools = mcpManager.getAllAvailableTools(assistant)
            val invalidNames = mcpTools
                .map { it.second }
                .distinct()
                .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
            if (invalidNames.isNotEmpty()) {
                throw InvalidMcpServerNamesException(invalidNames)
            }
            mcpTools.forEach { (serverId, serverName, tool) ->
                add(
                    Tool(
                        name = "mcp__${serverName}__${tool.name}",
                        description = tool.description ?: "",
                        parameters = { tool.inputSchema },
                        needsApproval = { tool.needsApproval },
                        execute = { mcpManager.callTool(serverId, tool.name, it.jsonObject) },
                    )
                )
            }
            // Google 兼容模式设置为 PREFER_FUNCTION_TOOLS 时，只要存在任意客户端函数工具，
            // GoogleProvider 会抑制内置 googleSearch；若助手同时开启了联网搜索，这里自动回退到外部搜索。
            if (!useExternalSearch &&
                assistant.enableWebSearch &&
                BuiltInTools.Search in model.tools &&
                isNotEmpty() &&
                providerSetting is ProviderSetting.Google &&
                providerSetting.builtInToolCompatMode == GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS
            ) {
                addAll(createSearchTools(settings))
            }
        }
        // 大输出统一保存为当前会话的持久化归档。模型优先通过 conversation_history 读取，
        // 只接受归档引用，不从工具输出中解析文件路径。
        return tools.map { tool -> withOutputTruncation(tool, conversationId) }
    }

    private fun withOutputTruncation(tool: Tool, conversationId: Uuid): Tool {
        if (tool.name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { truncateOutput(execute(it), conversationId) })
    }

    private suspend fun truncateOutput(
        output: List<UIMessagePart>,
        conversationId: Uuid,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fullText = textParts.joinToString("\n") { it.text }
        val archive = try {
            toolOutputStore.write(conversationId, fullText)
        } catch (error: java.io.IOException) {
            // The tool already ran. A storage failure must not turn a successful operation into a retry.
            Log.w(TAG, "Cannot archive tool output; retaining original", error)
            return output
        }
        Log.i(TAG, "truncateOutput: saved $totalChars chars to ${archive.archiveId}")
        return listOf(
            UIMessagePart.Text(
                text = buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("History ref: history://archive/${archive.archiveId}")
                    appendLine("Use conversation_history to read the previous result without re-running the tool")
                    appendLine()
                    append(fullText.take(TOOL_OUTPUT_PREVIEW_CHARS))
                },
                metadata = archive.metadata,
            )
        ) + output.filter { it !is UIMessagePart.Text }
    }

    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String?,
        conversationId: Uuid,
        hostAccess: Boolean,
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        val effectiveHostAccess = !workspace.isSsh() && hostAccess
        if (effectiveHostAccess) {
            localTools.ensureHostPrivilegeIfNeeded()
        }
        return createWorkspaceTools(
            workspaceId = workspaceId,
            workspaceRepository = workspaceRepository,
            cwd = cwd,
            conversationId = conversationId,
            backgroundShellManager = backgroundShellManager,
            hostAccess = effectiveHostAccess,
            appContext = if (workspace.isSsh()) null else context,
        )
    }
}
