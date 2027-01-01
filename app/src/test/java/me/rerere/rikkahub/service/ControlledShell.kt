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

    // A second real handle, launched outside the collaboration executor. It must not
    // publish its ordinary inbox event when the required build exits or is read.
    private val ordinaryExit = CountDownLatch(1)
    private val ordinaryPublished = CountDownLatch(1)
    private val ordinary = object : WorkspaceBackgroundCommand {
        override val logPath = "/tmp/test-ordinary.log"
        override fun waitFor(): Int { ordinaryExit.await(); return 0 }
        override fun kill() = ordinaryExit.countDown()
        override fun outputSize() = 0L
        override fun readOutput(offset: Long, maxBytes: Int) = byteArrayOf()
    }
    private var ordinaryId: String? = null

    suspend fun startOrdinary(chat: Uuid) {
        check(ordinaryId == null)
        ordinaryId = manager.start(chat, "workspace", "ordinary-job", "").id
    }

    fun finishOrdinary() {
        check(ordinaryId != null)
        ordinaryExit.countDown()
        check(ordinaryPublished.await(10, TimeUnit.SECONDS)) { "Ordinary exit not published" }
    }

    val manager = BackgroundShellManager(
        startCommand = { _, command, _, _, _ -> if (command == "ordinary-job") ordinary else this },
        acquire = { _, _ -> },
        release = { task -> if (task == ordinaryId) ordinaryPublished.countDown() else published.countDown() },
        info = {},
        title = { task, _ ->
            if (task.id != ordinaryId) {
                rendering.countDown()
                publish.await()
            }
            "command exited"
        },
    )
    lateinit var id: String
        private set

    fun finish() {
        exit.countDown()
        publish.countDown()
        check(published.await(10, TimeUnit.SECONDS)) { "Exit not published" }
    }

    fun close() {
        ordinaryExit.countDown()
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
