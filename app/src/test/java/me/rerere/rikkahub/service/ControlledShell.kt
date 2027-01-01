package me.rerere.rikkahub.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createShellOutputTool
import me.rerere.workspace.WorkspaceBackgroundCommand

/** Replace the external process and Android services, not the task handle, exit thread,
 * output reader, receipt or notice. The title is rendered after EXITED, before publication. */
internal class ControlledShell(private val readFirst: Boolean) : WorkspaceBackgroundCommand {
    private val exit = CountDownLatch(1)
    private val rendering = CountDownLatch(1)
    private val publish = CountDownLatch(1)
    private val published = CountDownLatch(1)
    private val log = "private-build-log".toByteArray()
    override val logPath = "/tmp/test-build.log"
    override fun waitFor(): Int { exit.await(); return 7 }
    override fun kill() = close()
    override fun outputSize() = log.size.toLong()
    override fun readOutput(offset: Long, maxBytes: Int) = log.copyOfRange(offset.toInt(), offset.toInt() + maxBytes)

    private val manager = BackgroundShellManager(
        startCommand = { _, _, _, _, _ -> this },
        acquire = { _, _ -> },
        release = { published.countDown() },
        info = {},
        title = { _, _ ->
            rendering.countDown()
            publish.await()
            "build exited"
        },
    )
    lateinit var id: String
        private set

    fun finish() {
        close()
        check(published.await(10, TimeUnit.SECONDS)) { "Exit not published" }
    }

    fun close() {
        exit.countDown()
        publish.countDown()
    }

    fun tools(chat: Uuid): List<Tool> {
        val output = createShellOutputTool(manager, chat)
        return listOf(
            Tool("workspace_shell", "launch background build") {
                id = manager.start(chat, "workspace", "build", "").id
                listOf(UIMessagePart.Text(id))
            },
            output.copy(execute = { args ->
                exit.countDown()
                if (readFirst) check(rendering.await(10, TimeUnit.SECONDS)) else finish()
                try {
                    output.execute(args)
                } finally {
                    finish()
                }
            }),
        )
    }
}
