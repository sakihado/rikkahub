package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.history.HistoryArchive
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import me.rerere.rikkahub.hostshell.HostShellExecutor
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.isFloatingChatWindowOn
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import me.rerere.rikkahub.service.ChatDiagnostics
import me.rerere.rikkahub.service.ChatService
import me.rerere.tts.provider.TTSManager
import kotlin.uuid.Uuid

class LocalTools(
    private val context: Context,
    private val eventBus: AppEventBus,
    private val ttsManager: TTSManager,
    private val settingsStore: SettingsStore,
    private val phoneUseManager: PhoneUseManager,
    private val filesManager: FilesManager,
    private val hostPrivilegeManager: HostPrivilegeManager,
    private val hostShellExecutor: HostShellExecutor,
    private val shellApprovalStore: ShellApprovalStore,
    private val diagnostics: ChatDiagnostics,
    private val chatService: Lazy<ChatService>,
) {
    val timeTool by lazy { buildTimeInfoTool() }

    val clipboardTool by lazy { buildClipboardTool(context) }

    val ttsTool by lazy { buildTextToSpeechTool(eventBus, ttsManager, settingsStore) }

    val askUserTool by lazy { buildAskUserTool() }

    val chartDisplayTool by lazy { buildChartDisplayTool() }

    val phoneUseTool by lazy {
        buildPhoneUseTool(
            ownPackageName = context.packageName,
            manager = phoneUseManager,
            isFloatingWindowOn = { isFloatingChatWindowOn(context, settingsStore.settingsFlow.value) },
            ensureControllerReady = {
                hostPrivilegeManager.ensurePrivilegedAccess(interactive = true)
            },
            isCheckedInSystem = { isPhoneUseCheckedInSystem(context) },
            saveScreenshot = { bytes ->
                filesManager.createChatFilesByByteArrays(
                    byteArrays = listOf(bytes),
                    displayName = "screenshot.jpg",
                    mimeType = "image/jpeg",
                ).first().toString()
            },
        )
    }

    internal fun getTools(
        options: List<LocalToolOption>, assistantId: Uuid, conversationId: Uuid, archive: HistoryArchive,
    ): List<Tool> {
        val tools = mutableListOf<Tool>()
        if (options.contains(LocalToolOption.TimeInfo)) {
            tools.add(timeTool)
        }
        if (options.contains(LocalToolOption.Clipboard)) {
            tools.add(clipboardTool)
        }
        if (options.contains(LocalToolOption.Tts)) {
            tools.add(ttsTool)
        }
        if (options.contains(LocalToolOption.AskUser)) {
            tools.add(askUserTool)
        }
        if (options.contains(LocalToolOption.ChartDisplay)) {
            tools.add(chartDisplayTool)
        }
        // 不支持的渠道和系统版本上，之前在别处开过（比如导入的备份）也不提供
        if (options.contains(LocalToolOption.PhoneUse) && PhoneUseManager.isSupported) {
            tools.add(phoneUseTool)
        }
        if (options.contains(LocalToolOption.AndroidShell) && !BuildConfig.IS_PLAY_STORE) {
            tools.add(
                buildAndroidShellTool(
                    approvalStore = shellApprovalStore,
                    conversationId = conversationId,
                    archive = archive,
                ) { command, asRoot, timeoutMs ->
                    hostShellExecutor.execute(command, asRoot, timeoutMs)
                }
            )
        }
        if (options.contains(LocalToolOption.SessionDiagnostics)) {
            tools += listOf(
                buildDebugSessionsTool(diagnostics, conversationId),
                buildDebugConversationTool(diagnostics, conversationId),
                buildDebugTraceTool(diagnostics, conversationId),
                buildDebugReadTool { args -> chatService.value.readDebug(conversationId, args) },
                buildDebugActionTool(),
            )
        }
        tools += globalDiagnosticTools(options) {
            settingsStore.settingsFlow.value.assistants.any {
                it.id == assistantId && LocalToolOption.GlobalDiagnostics in it.localTools
            }
        }
        return tools
    }

    suspend fun ensureHostPrivilegeIfNeeded() {
        if (!BuildConfig.IS_PLAY_STORE && !hostPrivilegeManager.backendState.value.isPrivileged) {
            hostPrivilegeManager.ensurePrivilegedAccess(interactive = false)
        }
    }

    fun clearConversationApprovals(conversationId: Uuid) {
        shellApprovalStore.clearConversation(conversationId.toString())
    }
}
