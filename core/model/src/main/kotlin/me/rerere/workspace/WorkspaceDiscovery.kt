package me.rerere.workspace

const val WORKSPACE_ROOT = "/workspace"

/** Literal name and optional line search. The API never accepts host paths or shell patterns. */
data class WorkspaceDiscovery(
    val path: String,
    val recursive: Boolean,
    val name: String,
    val limit: Int,
    val query: String? = null,
    val ignoreCase: Boolean = false,
) {
    fun validate() {
        val root = WORKSPACE_ROOT
        require(path == root || path.startsWith("$root/")) { "Use a directory under $root" }
        require(path.length <= 1024 && path.none { it.isISOControl() || it == '\\' } &&
            path.split('/').none { it == ".." || it == "." || it.startsWith(".l2s.") }) { "Invalid workspace path" }
        require(name.length <= 128 && limit in 1..100) { "Use a shorter name and a limit in 1..100" }
        require(query == null || (query.isNotBlank() && query.length <= 256 && query.none { it == '\n' || it == '\r' })) {
            "query must be a non-blank, single-line literal of at most 256 characters"
        }
    }
}

data class DiscoveryHit(val path: String, val directory: Boolean, val line: Int? = null, val snippet: String? = null)
data class DiscoveryPage(val hits: List<DiscoveryHit>, val skipped: Int, val truncated: Boolean)
