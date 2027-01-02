package me.rerere.rikkahub.service.acp

import me.rerere.workspace.WorkspaceStdio

/** A new protocol instance is scoped to one attempt. The session owner chooses when to load. */
fun workspaceTarget(cwd: String, fingerprint: String, open: () -> WorkspaceStdio) =
    AcpTarget(fingerprint) { previous, check, run ->
        AcpSessionTransport.connect(open) { transport ->
            val connection = AcpConnection(transport)
            connection.initialize()
            check()
            val backend = connection.session(cwd, previous)
            run(backend.sessionId, backend)
        }
    }
