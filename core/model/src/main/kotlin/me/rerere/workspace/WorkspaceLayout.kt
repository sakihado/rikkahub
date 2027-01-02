package me.rerere.workspace

/** 工作区在执行环境内的目录约定 */
data class WorkspaceLayout(
    /** 文件区在环境内的绝对路径, 也是 shell 的默认工作目录 */
    val workspaceDir: String,
    /** AI 写入时免强制审批的目录 */
    val writableRoots: List<String>,
    /** AI 写入时需要审批的挂载目录; 嵌套在 [writableRoots] 里时以更深的那一层为准 */
    val approvalRoots: List<String> = emptyList(),
    /** 环境中严格只读的挂载点列表, 优先级最高; 命中时 AI 写入/编辑工具在执行前直接硬拒绝 (不弹审批框) */
    val readOnlyRoots: List<String> = emptyList(),
    /** Paths not exposed to file tools, e.g. an inactive per-conversation host mount. */
    val unavailableRoots: List<String> = emptyList(),
) {
    /**
     * 先做纯词法路径归一化（折叠 `.` 与 `..`），消除 `/skills/../upload/x` 等目录穿越导致的权限误判；
     * 越过根目录（如 `/../workspace/a.txt`）时返回 null。
     */
    fun normalizeAbsolutePath(path: String): String? = normalizeAbsolutePath(path, emptySet())

    /** A tool path may name the Rootfs directly, but may not traverse out of a mounted scope. */
    fun normalizeToolPath(path: String): String? {
        val exposed = writableRoots + approvalRoots + readOnlyRoots + workspaceDir
        val boundaries = (exposed + unavailableRoots).mapTo(HashSet()) { it.trimEnd('/') }
        val normalized = normalizeAbsolutePath(path, boundaries) ?: return null
        val unavailable = unavailableRoots.deepestMatchLength(normalized) ?: return normalized
        // An explicit per-workspace submount is independent of an inactive broader host grant.
        return normalized.takeIf { (exposed.deepestMatchLength(it) ?: 0) > unavailable }
    }

    private fun normalizeAbsolutePath(path: String, boundaries: Set<String>): String? {
        val trimmed = path.trim()
        if (!trimmed.startsWith("/") || '\u0000' in trimmed) return null
        val segments = ArrayDeque<String>()
        trimmed.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (boundaries.isNotEmpty() && segments.joinToString("/", prefix = "/") in boundaries) return null
                    segments.removeLastOrNull() ?: return null
                }
                else -> segments.addLast(segment)
            }
        }
        return segments.joinToString(separator = "/", prefix = "/")
    }

    /** 存储区内的相对路径转成环境内的绝对路径 */
    fun absolutePath(area: WorkspaceStorageArea, path: String): String {
        val relative = path.trim('/')
        return when (area) {
            WorkspaceStorageArea.FILES -> if (relative.isEmpty()) workspaceDir else "$workspaceDir/$relative"
            WorkspaceStorageArea.LINUX -> "/$relative"
        }
    }

    /** 文件区内的绝对路径转成相对文件区的路径, 不在文件区内时原样返回 */
    fun relativeToWorkspace(path: String): String =
        path.removePrefix("$workspaceDir/").removePrefix(workspaceDir)

    /**
     * [path] 是否落在免强制审批的可写目录内：
     * 1. 若命中任意严格只读挂载 [readOnlyRoots]（含其子路径），始终返回 false（与底层只读保护保持一致）；
     * 2. 否则在 [writableRoots] 与 [approvalRoots] 间按最长匹配目录裁决。
     */
    fun isWritable(path: String): Boolean {
        val normalized = normalizeAbsolutePath(path) ?: return false
        if (readOnlyRoots.any { normalized.matchesRootPrefix(it) }) return false
        val writable = writableRoots.deepestMatchLength(normalized) ?: return false
        val approval = approvalRoots.deepestMatchLength(normalized) ?: return true
        return writable > approval
    }

    /**
     * [path] 是否落在严格只读的挂载目录内（含其子路径；优先级高于 [writableRoots] / [approvalRoots]，
     * 命中时文件写入/编辑工具直接报错拒绝，不弹无意义的写入审批框）。
     */
    fun isReadOnly(path: String): Boolean {
        val normalized = normalizeAbsolutePath(path) ?: return false
        return readOnlyRoots.any { normalized.matchesRootPrefix(it) }
    }

    private fun List<String>.deepestMatchLength(normalized: String): Int? =
        filter { normalized.matchesRootPrefix(it) }
            .maxOfOrNull { root -> if (root == "/") 1 else root.trimEnd('/').length }

    private fun String.matchesRootPrefix(root: String): Boolean {
        val cleanRoot = if (root == "/") "/" else root.trimEnd('/')
        if (cleanRoot == "/") return startsWith("/")
        return this == cleanRoot || startsWith("$cleanRoot/")
    }
}
