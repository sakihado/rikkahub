package me.rerere.workspace

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** A private, non-PTY connection. Closing it must unblock both readers and the writer. */
interface WorkspaceStdio : Closeable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
}
