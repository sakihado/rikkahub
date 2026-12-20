package me.rerere.rikkahub.di

import android.content.Context
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TranslationHistoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.sync.importer.DeepSeekMigrator
import me.rerere.workspace.MountAccess
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.SshConnectionPool
import org.koin.dsl.module
import org.koin.dsl.onClose
import java.io.File

val repositoryModule = module {
    single {
        ConversationRepository(get(), get(), get(), get(), get(), get(), get())
    }

    single {
        FolderRepository(get(), get())
    }

    single {
        MemoryRepository(get())
    }

    single {
        TranslationHistoryRepository(get())
    }

    single {
        GenMediaRepository(get())
    }

    single {
        MediaCreationRepository(context = get(), database = get(), dao = get(), json = get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            // 同一份挂载表同时用于 PRoot 的 -b 参数、文件工具的路径解析和只读/写入权限校验
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                    access = MountAccess.WRITABLE_AUTO,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.BUILTIN_SKILLS).apply { mkdirs() },
                    target = "/builtin_skills",
                    access = MountAccess.READ_ONLY,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                    access = MountAccess.READ_ONLY,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                    access = MountAccess.READ_ONLY,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, "host_bridge").apply { mkdirs() },
                    target = "/run/host_bridge",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
                WorkspaceBindMount(
                    source = android.os.Environment.getExternalStorageDirectory(),
                    target = "/sdcard",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
                WorkspaceBindMount(
                    source = android.os.Environment.getExternalStorageDirectory(),
                    target = "/storage/emulated/0",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
            ),
        )
    }

    single {
        RootfsInstaller(get())
    }

    single {
        SshConnectionPool()
    } onClose { it?.close() }

    single {
        WorkspaceRepository(get(), get(), get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get())
    }

    // [FORK-MERGE-POLICY: DRAFTS] Draft persistence uses ChatDraftManager (in AppModule); upstream ChatDraftStore is omitted.

    single {
        SkillManager(get(), get())
    }

    single {
        DeepSeekMigrator(get(), get(), get(), get())
    }
}
