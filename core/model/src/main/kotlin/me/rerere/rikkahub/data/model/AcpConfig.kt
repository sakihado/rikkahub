package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Null on ordinary chats. Only explicit Android consent may arm a fresh remote session. */
@Serializable
data class AcpConfig(
    val backendId: String = LOCAL,
    val binding: AcpSessionBinding? = null,
    val needsReset: Boolean = false,
) {
    fun invalidated() = copy(binding = null, needsReset = true)

    companion object {
        const val LOCAL = "local-proot:rikka-acp:1"
    }
}

@Serializable
data class AcpSessionBinding(
    val backendId: String,
    val remoteSessionId: String,
    val workspaceFingerprint: String,
    val tailMessageId: Uuid,
)
