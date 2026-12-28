package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class LocalWorkspaceBackendTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val root = "test-workspace"

    private fun createManager(shellRunner: WorkspaceShellRunner = HostShellRunner()): Pair<WorkspaceManager, File> {
        val skillsDir = tempFolder.newFolder("skills")
        val uploadDir = tempFolder.newFolder("upload")
        val manager = WorkspaceManager(
            baseDir = tempFolder.newFolder("workspaces"),
            shellRunner = shellRunner,
            bindMounts = listOf(
                WorkspaceBindMount(source = skillsDir, target = "/skills", access = MountAccess.WRITABLE_AUTO),
                WorkspaceBindMount(source = uploadDir, target = "/upload", access = MountAccess.READ_ONLY),
            ),
        )
        return manager to skillsDir
    }

    @Test
    fun layoutEnforcesWritableAndReadOnlyRootsWithNormalization() {
        val (manager, _) = createManager()
        val layout = manager.layout()

        assertEquals("/workspace", layout.workspaceDir)
        assertEquals(listOf("/workspace", "/tmp", "/skills"), layout.writableRoots)
        assertEquals(listOf("/upload"), layout.readOnlyRoots)

        assertTrue(layout.isWritable("/workspace"))
        assertTrue(layout.isWritable("/skills/demo/SKILL.md"))
        assertFalse(layout.isWritable("/upload/a.txt"))
        assertTrue(layout.isReadOnly("/upload/a.txt"))
        // 词法穿越（`..`）必须先归一化再判定，绝不能借可写前缀绕过只读检查
        assertFalse(layout.isWritable("/skills/../upload/a.txt"))
        assertTrue(layout.isReadOnly("/skills/../upload/a.txt"))
        assertFalse(layout.isWritable("/workspace-other/a.txt"))
        assertFalse(layout.isWritable("/"))
    }

    @Test
    fun writeAbsoluteTextRejectsReadOnlyMountsImmediately() {
        val (manager, _) = createManager()
        val backend = manager.backend(root)

        val err = assertThrows(IllegalArgumentException::class.java) {
            backend.writeAbsoluteText("/upload/evil.txt", "blocked", overwrite = true)
        }
        assertTrue(err.message!!.contains("read-only"))

        val traversalErr = assertThrows(IllegalArgumentException::class.java) {
            backend.writeAbsoluteText("/skills/../upload/evil.txt", "blocked", overwrite = true)
        }
        assertTrue(traversalErr.message!!.contains("read-only"))
    }

    @Test
    fun ordinaryWorkspaceWritesPublishOnceWithoutLaunchingShell() {
        val runner = RecordingShell()
        val (manager, _) = createManager(runner)
        val backend = manager.backend(root)
        val path = "/workspace/folder/a file.sh"
        val file = File(manager.filesDir(root), "folder/a file.sh")
        val first = backend.writeAbsoluteText("/workspace/folder/./a file.sh", "旧内容", overwrite = false)
        assertEquals(path, first.path)
        assertEquals(file.name, first.name)
        assertEquals(file.length(), first.sizeBytes)
        assertEquals(file.lastModified(), first.updatedAt)
        assertFalse(first.isDirectory)
        assertEquals("旧内容", file.readText())
        assertThrows(IllegalArgumentException::class.java) {
            backend.writeAbsoluteText(path, "should not overwrite", overwrite = false)
        }
        assertTrue(file.setExecutable(true))
        val permissions = Files.getPosixFilePermissions(file.toPath())
        val replacement = "#!/bin/sh\necho 新内容\n"
        file.inputStream().use { old ->
            val entry = backend.writeAbsoluteText(path, replacement, overwrite = true)
            // A stream already open on the old inode must not see truncated or replaced bytes.
            assertEquals("旧内容", old.readBytes().decodeToString())
            assertEquals(replacement, file.readText())
            assertEquals(replacement.toByteArray().size.toLong(), entry.sizeBytes)
            assertEquals(permissions, Files.getPosixFilePermissions(file.toPath()))
        }
        assertFalse(file.parentFile!!.list()!!.any { it.startsWith(".workspace-") })
        assertThrows(IllegalArgumentException::class.java) {
            backend.writeAbsoluteText("/workspace/folder", "not a file", overwrite = true)
        }
        assertEquals(0, runner.calls.size)
    }

    @Test
    fun androidStyleAncestorSymlinkAboveBaseDirStillUsesDirectHostWrite() {
        val runner = RecordingShell()
        val realDataData = tempFolder.newFolder("data_data")
        val dataUserZero = Files.createSymbolicLink(
            tempFolder.root.toPath().resolve("data_user_0"),
            realDataData.toPath(),
        )
        val baseDirUnderSymlink = File(dataUserZero.toFile(), "me.rerere.rikkahub/files/workspaces")
        val manager = WorkspaceManager(baseDir = baseDirUnderSymlink, shellRunner = runner)
        val backend = manager.backend(root)

        val rootEntry = backend.writeAbsoluteText("/workspace/rh03-root.txt", "line1\nline2\n", overwrite = true)
        val nestedEntry = backend.writeAbsoluteText("/workspace/sub/nested.txt", "hello android", overwrite = false)

        assertEquals("/workspace/rh03-root.txt", rootEntry.path)
        assertEquals("/workspace/sub/nested.txt", nestedEntry.path)
        assertEquals("line1\nline2\n", File(manager.filesDir(root), "rh03-root.txt").readText())
        assertEquals("hello android", File(manager.filesDir(root), "sub/nested.txt").readText())
        assertEquals("Ancestor OS symlink /data/user/0 must not force PRoot shell fallback", 0, runner.calls.size)
    }

    @Test
    fun leafParentAndDanglingSymlinksDelegateToShellWithoutHostWrites() {
        val runner = RecordingShell()
        val (manager, _) = createManager(runner)
        manager.ensureWorkspace(root)
        val files = manager.filesDir(root).toPath()
        val outside = tempFolder.newFolder("outside")
        val original = File(outside, "original.txt").apply { writeText("unchanged") }
        Files.createSymbolicLink(files.resolve("leaf"), original.toPath())
        Files.createSymbolicLink(files.resolve("dir"), outside.toPath())
        Files.createSymbolicLink(files.resolve("dangling"), File(outside, "missing").toPath())
        val backend = manager.backend(root)
        val paths = listOf("/workspace/leaf", "/workspace/dir/child/new", "/workspace/dangling")
        for (path in paths) {
            runner.resultPath = path
            assertEquals(path, backend.writeAbsoluteText(path, "via shell", overwrite = true).path)
            val call = runner.calls.last()
            assertTrue(call.command.contains(path))
            assertEquals("via shell", call.stdin!!.decodeToString())
        }
        assertEquals(paths.size, runner.calls.size)
        assertTrue(Files.isSymbolicLink(files.resolve("leaf")))
        assertTrue(Files.isSymbolicLink(files.resolve("dangling")))
        assertEquals(listOf("original.txt"), outside.list()!!.toList())
        assertEquals("unchanged", original.readText())
    }

    @Test
    fun rootfsAndNestedMountsUseShellAndRejectedPathsNeverWrite() {
        val runner = RecordingShell()
        val (manager, _) = createManager(runner)
        val nested = tempFolder.newFolder("mounted")
        val backend = manager.backend(root, extraMounts = listOf(
            WorkspaceBindMount(nested, "/workspace/mount", MountAccess.WRITABLE_ASK),
        ))
        val paths = listOf("/tmp/a", "/workspace-other/a", "/workspace/mount/a", "/skills/a")
        for (path in paths) {
            runner.resultPath = path
            assertEquals(path, backend.writeAbsoluteText(path, "test", overwrite = true).path)
        }
        for (path in listOf("/upload/file", "/workspace/mount/../a", "/workspace/../a", "/../workspace/a")) {
            assertThrows(IllegalArgumentException::class.java) {
                backend.writeAbsoluteText(path, "denied", overwrite = true)
            }
        }
        for (invalidRoot in listOf(".", "..")) {
            assertThrows(IllegalArgumentException::class.java) {
                manager.backend(invalidRoot).writeAbsoluteText("/workspace/new", "denied", overwrite = true)
            }
        }
        assertTrue(nested.delete())
        assertThrows(WorkspaceMountUnavailableException::class.java) {
            backend.writeAbsoluteText("/workspace/new", "denied", overwrite = true)
        }
        assertEquals(paths.size, runner.calls.size)
        assertTrue(manager.filesDir(root).list()!!.isEmpty())
    }

    private class RecordingShell : WorkspaceShellRunner {
        val calls = mutableListOf<WorkspaceShellContext>()
        var resultPath = ""
        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
            calls += context
            return WorkspaceCommandResult(0, "f\u00009\u0000100\u0000$resultPath\u0000", "")
        }
    }

    @Test
    fun layoutConvertsBetweenAreaAndAbsolutePaths() {
        val layout = WorkspaceLayout(workspaceDir = "/workspace", writableRoots = emptyList())

        assertEquals("/workspace", layout.absolutePath(WorkspaceStorageArea.FILES, ""))
        assertEquals("/workspace/src/a.kt", layout.absolutePath(WorkspaceStorageArea.FILES, "src/a.kt"))
        assertEquals("/", layout.absolutePath(WorkspaceStorageArea.LINUX, ""))
        assertEquals("/etc/hostname", layout.absolutePath(WorkspaceStorageArea.LINUX, "etc/hostname"))
        assertEquals("", layout.relativeToWorkspace("/workspace"))
        assertEquals("src", layout.relativeToWorkspace("/workspace/src"))
        assertEquals("src", layout.relativeToWorkspace("src"))
    }

    @Test
    fun createDirectoryRejectsExistingAndEscapingPaths() {
        val (manager, _) = createManager()
        manager.ensureWorkspace(root)
        val backend = manager.backend(root)

        val entry = backend.createDirectory(WorkspaceStorageArea.FILES, "data")
        assertEquals("data", entry.path)
        assertTrue(entry.isDirectory)
        assertEquals("data/sub", backend.createDirectory(WorkspaceStorageArea.FILES, "data/sub").path)
        assertEquals(listOf("sub"), backend.listFiles(WorkspaceStorageArea.FILES, "data").map { it.name })

        backend.writeText("a.txt", "hello", overwrite = true)
        listOf("data", "a.txt", "../outside", "missing/sub").forEach { path ->
            assertThrows(IllegalArgumentException::class.java) {
                backend.createDirectory(WorkspaceStorageArea.FILES, path)
            }
        }
    }

    @Test
    fun fileWrittenByAreaPathIsReadableByAbsolutePath() {
        val (manager, skillsDir) = createManager()
        val backend = manager.backend(root)

        backend.writeText("notes/a.txt", "hello", overwrite = true)
        File(skillsDir, "demo.md").writeText("skill")

        assertEquals(5L, backend.absoluteFileSize("/workspace/notes/a.txt"))
        val workspaceFile = ByteArrayOutputStream()
        backend.exportAbsoluteFile("/workspace/notes/a.txt", workspaceFile)
        assertEquals("hello", workspaceFile.toString(Charsets.UTF_8.name()))

        val skillFile = ByteArrayOutputStream()
        backend.exportAbsoluteFile("/skills/demo.md", skillFile)
        assertEquals("skill", skillFile.toString(Charsets.UTF_8.name()))

        assertEquals(
            File(manager.filesDir(root), "notes/a.txt").canonicalFile,
            backend.localFile(WorkspaceStorageArea.FILES, "notes/a.txt"),
        )
    }

    @Test
    fun terminalLaunchSharesMountTableWithCommandExecution() {
        val nativeLibraryDir = tempFolder.newFolder("native")
        val (manager, skillsDir) = createManager(ProotShellRunner(nativeLibraryDir))
        manager.ensureWorkspace(root)

        val launch = manager.terminalLaunch(root, shellCompatibilityMode = true)!!

        assertEquals(File(nativeLibraryDir, "libproot_exec.so").absolutePath, launch.executable)
        assertEquals(manager.filesDir(root).absolutePath, launch.cwd)
        assertEquals(
            listOf("--root-id", "--link2symlink", "--kill-on-exit", "-r", manager.linuxDir(root).absolutePath),
            launch.args.take(5),
        )
        assertTrue(launch.args.containsAll(listOf("-w", "/workspace")))
        assertTrue("${manager.filesDir(root).absolutePath}:/workspace" in launch.args)
        assertTrue("${skillsDir.absolutePath}:/skills" in launch.args)
        assertTrue(launch.args.any { it.endsWith(":/upload") })
        // 空 Rootfs 里没有 bash, 回退到 /bin/sh
        assertEquals(listOf("USER=root", "SHELL=/bin/sh", "/bin/sh"), launch.args.takeLast(3))
        assertTrue("PROOT_NO_SECCOMP=1" in launch.env)
        assertTrue("TMPDIR=${manager.tempDir(root).absolutePath}" in launch.env)
    }

    @Test
    fun hostShellRunnerHasNoInteractiveTerminal() {
        val (manager, _) = createManager()
        assertEquals(null, manager.terminalLaunch(root, shellCompatibilityMode = false))
    }

    @Test
    fun sessionHostAccessMountsSdcardStrictlyReadOnlyAndDefaultsToIsolated() {
        val nativeLibraryDir = tempFolder.newFolder("native")
        val skillsDir = tempFolder.newFolder("skills")
        val bridgeDir = tempFolder.newFolder("host_bridge")
        val sdcardDir = tempFolder.newFolder("sdcard")
        File(sdcardDir, "secret.md").writeText("sdcard-content")

        val manager = WorkspaceManager(
            baseDir = tempFolder.newFolder("workspaces"),
            shellRunner = ProotShellRunner(nativeLibraryDir),
            bindMounts = listOf(
                WorkspaceBindMount(source = skillsDir, target = "/skills", access = MountAccess.WRITABLE_AUTO),
                WorkspaceBindMount(
                    source = bridgeDir,
                    target = "/run/host_bridge",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
                WorkspaceBindMount(
                    source = sdcardDir,
                    target = "/sdcard",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
                WorkspaceBindMount(
                    source = sdcardDir,
                    target = "/storage/emulated/0",
                    access = MountAccess.READ_ONLY,
                    sessionHostMount = true,
                ),
            ),
        ).also { it.ensureWorkspace(root) }

        // 默认状态（hostAccess = false）：完全隔离，不挂载 /sdcard、/storage/emulated/0 或 /run/host_bridge
        val isolatedBackend = manager.backend(root)
        assertFalse(isolatedBackend.layout.isReadOnly("/sdcard/secret.md"))
        assertEquals(listOf("/workspace", "/tmp", "/skills"), isolatedBackend.layout.writableRoots)
        assertEquals(
            File(manager.linuxDir(root), "sdcard/secret.md").canonicalFile,
            isolatedBackend.localAbsoluteFile("/sdcard/secret.md"),
        )
        val isolatedLaunch = manager.terminalLaunch(root, shellCompatibilityMode = false)!!
        assertFalse(isolatedLaunch.args.any { it.endsWith(":/sdcard") })
        assertFalse(isolatedLaunch.args.any { it.endsWith(":/storage/emulated/0") })
        assertFalse(isolatedLaunch.args.any { it.endsWith(":/run/host_bridge") })
        assertTrue(isolatedLaunch.args.any { it.endsWith(":/skills") })

        // 会话显式开启本机只读挂载（hostAccess = true）：可读 /sdcard 与 /storage/emulated/0，但全盘严格只读
        val roBackend = manager.backend(root, hostAccess = true)
        assertEquals(14L, roBackend.absoluteFileSize("/sdcard/secret.md"))
        assertEquals(14L, roBackend.absoluteFileSize("/storage/emulated/0/secret.md"))
        assertTrue(roBackend.layout.isReadOnly("/sdcard/secret.md"))
        assertTrue(roBackend.layout.isReadOnly("/sdcard/Download/RikkaHub/out.apk"))
        assertTrue(roBackend.layout.isReadOnly("/storage/emulated/0/Download/RikkaHub/out.apk"))
        assertFalse(roBackend.layout.isWritable("/sdcard/Download/RikkaHub/out.apk"))
        assertThrows(IllegalArgumentException::class.java) {
            roBackend.writeAbsoluteText("/sdcard/Download/RikkaHub/out.txt", "nope", overwrite = true)
        }
        val roLaunch = manager.terminalLaunch(root, shellCompatibilityMode = false, hostAccess = true)!!
        assertTrue(roLaunch.args.any { it.endsWith(":/sdcard") })
        assertTrue(roLaunch.args.any { it.endsWith(":/storage/emulated/0") })
        assertTrue(roLaunch.args.any { it.endsWith(":/run/host_bridge") })
    }

    @Test
    fun filePageUsesPhysicalWritableDirectoriesNotAgentApprovalRootsOrMountPlaceholders() {
        val (manager, skills) = createManager()
        manager.ensureWorkspace(root)
        val backend = manager.backend(root)
        val linux = manager.linuxDir(root)
        val area = WorkspaceStorageArea.LINUX
        File(linux, "root").mkdir()
        assertFalse(backend.layout.isWritable("/root"))
        backend.createDirectory(area, "root/notes")
        backend.importFile(area, "root/notes", "data", "text".byteInputStream())
        assertEquals("text", File(linux, "root/notes/data").readText())

        for (path in listOf("upload", "skills", "workspace", "proc")) {
            val placeholder = File(linux, path).apply { mkdir() }
            assertThrows(WorkspaceReadOnlyException::class.java) { backend.createDirectory(area, "$path/notes") }
            assertThrows(WorkspaceReadOnlyException::class.java) {
                backend.importFile(area, path, "data", "text".byteInputStream())
            }
            assertTrue(placeholder.list()!!.isEmpty())
        }
        assertTrue(skills.list()!!.isEmpty())
        Files.createSymbolicLink(File(linux, "alias").toPath(), File(linux, "upload").toPath())
        assertThrows(WorkspaceReadOnlyException::class.java) {
            backend.importFile(area, "alias", "copy", "text".byteInputStream())
        }
    }

    @Test
    fun importConfinesDisplayNameAndDoesNotHideUserFilesOrReplaceConcurrentEdits() {
        val (manager, _) = createManager()
        val backend = manager.backend(root)
        val area = WorkspaceStorageArea.FILES
        val inbox = File(manager.filesDir(root), "inbox")
        File(inbox, "old").mkdirs()
        for (name in listOf("", " ", ".", "..", "old/a", "old\\a", "../a", "/a", "a\u0000b")) {
            assertThrows(IllegalArgumentException::class.java) {
                backend.importFile(area, "inbox", name, "text".byteInputStream())
            }
        }
        val userFile = File(inbox, ".workspace-import-notes.txt").apply { writeText("mine") }
        val existing = File(inbox, "notes.txt")
        val input = object : java.io.ByteArrayInputStream("copy".toByteArray()) {
            override fun close() {
                existing.writeText("concurrent")
                assertEquals(setOf("old", userFile.name, existing.name), backend.listFiles(area, "inbox").map { it.name }.toSet())
                super.close()
            }
        }
        val entry = backend.importFile(area, "inbox", existing.name, input)
        assertEquals("inbox/notes (1).txt", entry.path)
        assertEquals("concurrent", existing.readText())
        assertEquals("mine", userFile.readText())
        val output = ByteArrayOutputStream()
        backend.exportFile(area, entry.path, output)
        assertEquals("copy", output.toString())
    }

    @Test
    fun interruptedImportDoesNotPublishPartialFileOrLeaveTemporaryFile() {
        val (manager, _) = createManager()
        manager.ensureWorkspace(root)
        val backend = manager.backend(root)
        val brokenInput = object : java.io.InputStream() {
            private var readOnce = false
            override fun read(): Int {
                if (readOnce) throw java.io.IOException("read failed")
                readOnce = true
                return 'x'.code
            }
        }
        assertThrows(java.io.IOException::class.java) {
            backend.importFile(WorkspaceStorageArea.FILES, "", "partial.txt", brokenInput)
        }
        val files = manager.filesDir(root)
        assertFalse(File(files, "partial.txt").exists())
        assertTrue(files.walkTopDown().none { it.name.startsWith(".workspace-import-") })
        assertThrows(IllegalArgumentException::class.java) {
            backend.importFile(WorkspaceStorageArea.FILES, "removed-dir", "file.txt", "data".byteInputStream())
        }
        assertFalse(File(files, "removed-dir").exists())
        assertTrue(files.delete())
        assertThrows(IllegalArgumentException::class.java) {
            backend.importFile(WorkspaceStorageArea.FILES, "", "file.txt", "data".byteInputStream())
        }
        assertFalse(files.exists())
    }

}
