package me.rerere.rikkahub.hostshell

data class HostShellResult(
    val exitCode: Int,
    val stdoutBytes: ByteArray,
    val stderrBytes: ByteArray,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    val effectiveIdentity: String = "",
) {
    val stdout: String get() = stdoutBytes.toString(Charsets.UTF_8)
    val stderr: String get() = stderrBytes.toString(Charsets.UTF_8)
}
