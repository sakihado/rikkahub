package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.WorkspaceRepository

internal fun backgroundShellManager(context: Context, workspaceRepository: WorkspaceRepository) =
    BackgroundShellManager(
        startCommand = workspaceRepository::startBackgroundCommand,
        acquire = { id, chat -> BackgroundShellForegroundService.acquire(context, id, chat) },
        release = { id -> BackgroundShellForegroundService.release(context, id) },
        title = { task, stopped ->
            val command = task.commandPreview()
            if (stopped) context.getString(R.string.background_shell_notice_stopped, command)
            else context.getString(R.string.background_shell_notice_exited, task.exitCode ?: -1, command)
        },
        info = { Log.i("BackgroundShellManager", it) },
    )
