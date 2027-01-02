package me.rerere.rikkahub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import me.rerere.rikkahub.hostshell.HostShellExecutor
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.RootPhoneController
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.ChatDiagnostics
import me.rerere.rikkahub.service.ChatDraftManager
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ConversationFacade
import me.rerere.rikkahub.service.HostBridgeDaemon
import me.rerere.rikkahub.service.MediaCreationService
import java.io.File
import me.rerere.rikkahub.ui.floating.ChatFloatingWindows
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        PhoneUseManager()
    }

    single {
        HostPrivilegeManager(context = get())
    }

    single {
        ShellApprovalStore()
    }

    single {
        HostShellExecutor(
            context = get(),
            privilegeManager = get(),
        )
    }

    single {
        RootPhoneController(
            context = get(),
            executor = get(),
        )
    }

    single {
        val context: android.content.Context = get()
        HostBridgeDaemon(
            bridgeDir = File(context.filesDir, "host_bridge"),
            executor = get(),
        )
    }

    single {
        ChatDiagnostics(scope = get<CoroutineScope>(), elapsedMillis = android.os.SystemClock::elapsedRealtime) {
            File(get<android.content.Context>().noBackupFilesDir, "diagnostics")
        }
    }

    single {
        LocalTools(get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) { id, args ->
            get<ChatService>().readDebug(id, args)
        }
    }

    single { AppScope() }
    single<CoroutineScope> { get<AppScope>() }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.analytics
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get(), get(), get())
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
        )
    }

    // ChatService 只在后台才用到，延迟创建
    single {
        ChatFloatingTracker(
            appScope = get(),
            lazyChatService = lazy { get() },
            settingsStore = get(),
        )
    }

    // 同上，进程启动即开始监听前后台切换
    single(createdAtStart = true) {
        ChatFloatingWindows(
            context = get(),
            appScope = get(),
            tracker = get(),
            settingsStore = get(),
            phoneUseManager = get(),
            lazyChatService = lazy { get() },
        )
    }

    single { ToolOutputStore(get()) }

    single {
        ChatToolFactory(
            files = get(),
            context = get(),
            memoryRepository = get(),
            conversationRepository = get(),
            toolOutputStore = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            backgroundShellManager = get(),
        )
    }

    single {
        me.rerere.rikkahub.service.backgroundShellManager(
            context = get(),
            workspaceRepository = get(),
        )
    }

    single<me.rerere.rikkahub.data.ai.context.RequestMeter> {
        me.rerere.rikkahub.data.ai.AppRequestMeter
    }

    single {
        val manager = get<me.rerere.ai.provider.ProviderManager>()
        ChatRequestFactory(
            manager::getProviderByType, get(), get(),
            me.rerere.rikkahub.data.ai.AndroidRequestHost(get(), get(), get(), get(), get()),
        )
    }

    single {
        val context: android.content.Context = get()
        ChatDraftManager(
            storageFile = File(context.filesDir, me.rerere.rikkahub.service.CHAT_DRAFTS_FILE),
            scope = get<AppScope>(),
            json = get(),
        )
    }

    single { me.rerere.rikkahub.data.files.AttachmentCopies() }
    single {
        me.rerere.rikkahub.service.androidChatService(
            host = me.rerere.rikkahub.service.AndroidGenerationHost(get(), get()),
            copies = get(),
            favorites = get(),
            context = get(),
            appScope = get(),
            settingsStore = get(),
            conversationRepo = get(),
            requestFactory = get(),
            memoryConsolidationScheduler = get(),
            translationHandler = get(),
            metaGenerator = get(),
            filesManager = get(),
            projectRepository = get(),
            backgroundShellManager = get(),
            // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Keep ChatDraftManager + HostShell deps; drop upstream ChatDraftStore.
            chatDraftManager = get(),
            requestHost = { id ->
                val local = get<LocalTools>()
                val workspaces = get<WorkspaceRepository>()
                val workspace = workspaces.getById(id.toString())
                check(local.hostSupported && workspace != null && workspace.type == me.rerere.workspace.WorkspaceType.LOCAL.name &&
                    workspace.shellStatus == me.rerere.workspace.WorkspaceShellStatus.READY.name) { "需要可用的本地工作区" }
                check(get<HostPrivilegeManager>().ensurePrivilegedAccess(interactive = true)) { "设备未授予宿主访问" }
                check(workspaces.getById(workspace.id) == workspace) { "工作区已变更，请重新确认" }
            },
            shellApprovalStore = get(),
            diagnostics = get(),
            workspaceRepository = get(),
        )
    }
    single<ConversationFacade> { get<ChatService>() }
    single { me.rerere.rikkahub.service.ConversationFavorites(get<ChatService>().favoriteChanges, get()) }
    single<me.rerere.rikkahub.service.ChatControls> { get<ChatService>() }

    single {
        MediaCreationService(
            context = get(),
            appScope = get(),
            settingsStore = get(),
            repository = get(),
            manager = get(),
            remoteFileStore = get(),
            okHttpClient = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            projectRepo = get(),
            settingsStore = get(),
            filesManager = get()
        )
    }
}
