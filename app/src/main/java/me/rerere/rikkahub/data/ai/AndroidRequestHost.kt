package me.rerere.rikkahub.data.ai

import android.content.Context
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.subagent.childFiles
import me.rerere.rikkahub.data.ai.subagent.childWorkspace
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.accessKey
import me.rerere.rikkahub.data.ai.transformers.RemoteEnvironmentCache
import me.rerere.rikkahub.data.ai.transformers.VisualBookSpec
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentReader
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentSnapshot
import me.rerere.rikkahub.data.ai.transformers.renderBook
import me.rerere.rikkahub.data.db.entity.isSsh
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ConversationOptions

internal class AndroidRequestHost(
    private val context: Context,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    filesManager: FilesManager,
    private val workspaces: WorkspaceRepository,
) : ChatRequestHost, RequestWorkspace {
    private val remote = RemoteEnvironmentCache()
    override val workspace get() = this
    override val media = GeneratedMediaSaver(filesManager::saveGeneratedImage)
    override fun prompt(binding: LocalTurnBinding, nickname: String) = androidPrompt(binding.role, binding.target.model, nickname)
    override fun readDocument(part: me.rerere.ai.ui.UIMessagePart.Document, file: java.io.File) =
        me.rerere.rikkahub.data.ai.transformers.readDocumentContent(part, file)

    override fun invalidSummary() = context.getString(R.string.chat_page_compress_tool_call_response)
    override fun render(document: UIMessagePart.Document, file: File, spec: VisualBookSpec, progress: (String) -> Unit) =
        context.renderBook(document, file, spec, progress)

    private suspend fun selected(id: String, key: String) = workspaces.getById(id)?.takeIf { it.accessKey() == key }
    override suspend fun current(id: String, key: String, host: Boolean) =
        selected(id, key) != null && (!host || chatToolFactory.hostReady)
    override suspend fun layout(id: String, key: String, host: Boolean) =
        selected(id, key)?.let { workspaces.layoutOf(it, host && !it.isSsh()) }
    override suspend fun child(id: String, key: String, cwd: String?) = selected(id, key)?.let { ws ->
        ws.childWorkspace { workspaces.childFiles(ws, cwd, it) }
    }
    override fun reader(): suspend (String, String?, Boolean) -> WorkspaceEnvironmentSnapshot? {
        val reader = WorkspaceEnvironmentReader(remote)
        return { id, cwd, host -> reader.capture(workspaces, id, cwd, host) }
    }

    override suspend fun memory(id: String) = buildMemoryPrompt(memoryRepository.getFiles(id))
    override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
        chatToolFactory.options(inputs, chat, switchable, executing)
    override suspend fun tools(
        resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
        live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
    ) = chatToolFactory.createTools(resources, scope, options, conversationId, live, currentHandoff, currentHistory)
}
