package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RootfsPatcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `patch cleans up legacy trash wrappers and installs read-only host-sh probe`() {
        val rootfs = tempFolder.newFolder("rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/sh").writeText("#!/bin/sh\n")
        File(rootfs, "etc").mkdirs()

        // 模拟旧版本遗留的回收站包装脚本与旧补丁版本号
        val legacyBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
        val legacyLibexec = File(rootfs, "usr/local/libexec").apply { mkdirs() }
        File(legacyBin, "rm").writeText("#!/bin/sh\n# move to .Trash-RikkaHub\n")
        File(legacyBin, "rmdir").writeText("#!/bin/sh\n# move to .Trash-RikkaHub\n")
        File(legacyBin, "unlink").writeText("#!/bin/sh\n# move to .Trash-RikkaHub\n")
        File(legacyLibexec, "rikkahub-sdcard-trash").writeText("#!/bin/sh\nTRASH=/sdcard/.Trash-RikkaHub\n")
        // 非 RikkaHub 创建的用户自定义工具不得被误删
        val customTool = File(legacyBin, "my-tool").apply { writeText("#!/bin/sh\necho hi\n") }
        File(rootfs, "etc/.rikkahub-patched").writeText("6")

        RootfsPatcher().patch(rootfs, listOf("1.1.1.1"))

        assertFalse(File(legacyBin, "rm").exists())
        assertFalse(File(legacyBin, "rmdir").exists())
        assertFalse(File(legacyBin, "unlink").exists())
        assertFalse(File(legacyLibexec, "rikkahub-sdcard-trash").exists())
        assertTrue(customTool.exists())

        val hostSh = File(legacyBin, "host-sh")
        assertTrue(hostSh.isFile && hostSh.canExecute())
        val script = hostSh.readText()
        // 不再包含 -r/--root 特权参数
        assertFalse(script.contains("X-As-Root"))
        assertTrue(File(rootfs, "etc/resolv.conf").readText().contains("nameserver 1.1.1.1"))
    }

    @Test
    fun `patch preserves sticky mode and files for newly created repaired and repeated temp dirs`() {
        val rootfs = tempFolder.newFolder("temp-rootfs")
        File(rootfs, "bin/sh").apply { parentFile!!.mkdirs(); writeText("#!/bin/sh\n") }
        val varTmp = File(rootfs, "var/tmp").apply { mkdirs() }
        val preserved = File(varTmp, "keep-me").apply { writeText("untouched") }
        Files.setAttribute(varTmp.toPath(), "unix:mode", 0x1FF)
        assertEquals(0x1FF, Files.getAttribute(varTmp.toPath(), "unix:mode") as Int and 0xFFF)

        RootfsPatcher().patch(rootfs)
        assertTempMode(File(rootfs, "tmp"))
        assertTempMode(varTmp)
        assertEquals("untouched", preserved.readText())

        File(rootfs, "tmp").deleteRecursively()
        RootfsPatcher().patch(rootfs)
        RootfsPatcher().patch(rootfs)
        assertTempMode(File(rootfs, "tmp"))
        assertTempMode(varTmp)
        assertEquals("untouched", preserved.readText())
    }

    @Test
    fun `temp symlink to external directory is never chmodded`() {
        val rootfs = tempFolder.newFolder("linked-rootfs")
        File(rootfs, "bin/sh").apply { parentFile!!.mkdirs(); writeText("#!/bin/sh\n") }
        val external = tempFolder.newFolder("outside-temp")
        val link = File(rootfs, "tmp")
        Files.createSymbolicLink(link.toPath(), external.toPath())
        val before = Files.getAttribute(external.toPath(), "unix:mode") as Int

        RootfsPatcher().patch(rootfs)

        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals(before, Files.getAttribute(external.toPath(), "unix:mode") as Int)
    }

    @Test
    fun `linked var cannot redirect creation permission repair or startup cleanup`() {
        val manager = WorkspaceManager(tempFolder.newFolder("workspaces"))
        manager.ensureWorkspace("test")
        val rootfs = manager.linuxDir("test")
        File(rootfs, "etc").mkdir()
        val link = File(rootfs, "var").toPath()
        for (target in listOf(tempFolder.newFolder("outside"), File(rootfs, "other").apply { mkdir() })) {
            Files.createSymbolicLink(link, target.toPath())
            try {
                val otherTmp = File(target, "tmp")
                RootfsPatcher().patch(rootfs)
                assertFalse(otherTmp.exists())
                otherTmp.mkdir()
                Files.setAttribute(otherTmp.toPath(), "unix:mode", 0x1C0)
                val saved = File(otherTmp, "saved").apply { writeText("keep") }
                RootfsPatcher().patch(rootfs)
                assertEquals(0x1C0, Files.getAttribute(otherTmp.toPath(), "unix:mode") as Int and 0xFFF)
                assertTempMode(File(rootfs, "tmp"))
                manager.cleanupAllTempDirs()
                assertEquals("keep", saved.readText())
                assertTrue(Files.isSymbolicLink(link))
                assertFalse(File(rootfs, "tmp").exists())
            } finally {
                Files.delete(link)
            }
        }
    }

    private fun assertTempMode(dir: File) {
        val mode = Files.getAttribute(dir.toPath(), "unix:mode") as Int
        assertEquals(0x3FF, mode and 0xFFF)
    }

    @Test
    fun `host-sh fails closed with exit 126 when endpoint mount is absent`() {
        val rootfs = tempFolder.newFolder("rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/sh").writeText("#!/bin/sh\n")
        RootfsPatcher().patch(rootfs)

        val hostSh = File(rootfs, "usr/local/bin/host-sh")
        val isolatedScript = hostSh.readText().replace(
            "/run/host_bridge/endpoint",
            File(tempFolder.root, "nonexistent_endpoint").absolutePath,
        )
        val runner = tempFolder.newFile("host-sh-test").apply {
            writeText(isolatedScript)
            setExecutable(true, false)
        }

        val proc = ProcessBuilder("/bin/sh", runner.absolutePath, "getprop ro.build.version.release")
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()

        assertEquals(126, exit)
        assertTrue(output.contains("Host access is disabled for this conversation"))
    }
}
