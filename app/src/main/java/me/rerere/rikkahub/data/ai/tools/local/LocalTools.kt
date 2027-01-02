package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.utils.readClipboardText
import me.rerere.rikkahub.utils.writeClipboardText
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
import kotlinx.serialization.json.JsonObject
import me.rerere.tts.provider.TTSManager
import kotlin.uuid.Uuid

class LocalTools internal constructor(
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
    private val readDebug: suspend (Uuid, JsonObject) -> String,
) {
    val timeTool by lazy { buildTimeInfoTool() }

    val clipboardTool by lazy { buildClipboardTool(context::readClipboardText, context::writeClipboardText) }

    val ttsTool by lazy {
        buildTextToSpeechTool(
            guidance = { settingsStore.settingsFlow.value.getSelectedTTSProvider()?.let { ttsManager.getPromptGuidance(it) }.orEmpty() },
            speak = { eventBus.emit(AppEvent.Speak(it)) },
        )
    }

    val askUserTool by lazy { buildAskUserTool() }

    val chartDisplayTool by lazy { buildChartDisplayTool() }

    internal val hostSupported get() = !BuildConfig.IS_PLAY_STORE
    internal val backend get() = hostPrivilegeManager.backendState.value
    internal val phoneAvailable get() = me.rerere.rikkahub.phoneuse.phoneUseSupported && isFloatingChatWindowOn(context, settingsStore.settingsFlow.value)

    private fun phoneUseTool(allowed: () -> Boolean) = buildPhoneUseTool(
        allowed = allowed,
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

    internal fun getTools(
        option: LocalToolOption, conversationId: Uuid, archive: HistoryArchive, allowed: () -> Boolean,
    ): List<Tool> = when (option) {
        LocalToolOption.TimeInfo -> listOf(timeTool)
        LocalToolOption.Clipboard -> listOf(clipboardTool)
        LocalToolOption.Tts -> listOf(ttsTool)
        LocalToolOption.AskUser -> listOf(askUserTool)
        LocalToolOption.ChartDisplay -> listOf(chartDisplayTool)
        LocalToolOption.PhoneUse -> listOf(phoneUseTool(allowed))
        LocalToolOption.AndroidShell -> listOf(
            buildAndroidShellTool(shellApprovalStore, conversationId, archive::retainShellResult, allowed = allowed) { command, asRoot, timeoutMs ->
                check(!asRoot || backend.supportsUid0) { "Root is not available on this device" }
                hostShellExecutor.execute(command, asRoot, timeoutMs)
            },
        )
        LocalToolOption.SessionDiagnostics -> listOf(
            buildDebugSessionsTool { diagnostics.sessionsJson(conversationId) },
            buildDebugConversationTool { target, request, wait -> diagnostics.awaitConversation(conversationId, target, request, wait) },
            buildDebugTraceTool { target, after, limit -> diagnostics.traceJson(conversationId, target, after, limit) },
            buildDebugReadTool { args -> readDebug(conversationId, args) },
            buildDebugActionTool(),
        )
        LocalToolOption.GlobalDiagnostics -> globalDiagnosticTools(listOf(option), allowed)
        is LocalToolOption.Subagents -> emptyList() // Bound after filtering the parent table.
    }

    suspend fun ensureHostPrivilegeIfNeeded() {
        if (hostSupported && !hostPrivilegeManager.backendState.value.isPrivileged) {
            hostPrivilegeManager.ensurePrivilegedAccess(interactive = false)
        }
    }
}
