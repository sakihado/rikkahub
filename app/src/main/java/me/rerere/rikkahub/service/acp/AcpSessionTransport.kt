package me.rerere.rikkahub.service.acp

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.workspace.WorkspaceStdio

internal enum class AcpFailure(val description: String) {
    AUTH("ACP 未认证，请在工作区终端完成 CLI 登录后新建远端会话"),
    VERSION("外部 Agent 不支持 ACP v1"),
    IO("ACP 连接中断或超时，请检查工作区 /usr/local/bin/rikka-acp"),
    PROTOCOL("ACP 消息格式无效"),
    RESET("远端会话不可续接。已保留本地记录，请在 ACP 设置中新建远端会话"),
    WORKSPACE("ACP 仅支持已就绪且关闭宿主访问的本地 Rootfs 工作区"),
    TEXT("ACP 仅支持新的纯文本消息，不支持附件、续写或重新生成"),
}

internal class AcpException(val kind: AcpFailure) : Exception(kind.description)
internal fun invalid(): Nothing = throw AcpException(AcpFailure.PROTOCOL)
internal fun disconnected(): Nothing = throw AcpException(AcpFailure.IO)
internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.required(key: String) = string(key)?.takeIf { it.isNotBlank() } ?: invalid()
internal fun rpc(method: String, params: JsonObject, id: Int? = null) = buildJsonObject {
    put("jsonrpc", "2.0")
    if (id != null) put("id", id)
    put("method", method)
    put("params", params)
}

private const val MAX_FRAME = 2 * 1024 * 1024

/** One private process per production turn. Neither pipe contents nor decoder exceptions are logged. */
internal class AcpSessionTransport private constructor(private val process: WorkspaceStdio) {
    private data class Write(val bytes: ByteArray, val sent: CompletableDeferred<Boolean>)

    // These three pumps must survive caller cancellation until the cancel notification has been
    // flushed. The owner always tears them down (including blocked OS reads/writes) in finally.
    private val pumps = CoroutineScope(Dispatchers.IO)
    private val writes = Channel<Write>(4)
    val frames = Channel<JsonObject>(8)
    private var nextId = 0

    private fun start() {
        pumps.launch {
            try {
                val discard = ByteArray(4096)
                while (process.stderr.read(discard) >= 0) currentCoroutineContext().ensureActive()
            } catch (_: Exception) {
                // Redact by construction, including credentials split across reads.
            }
        }
        pumps.launch {
            try {
                val input = process.stdout.buffered()
                while (true) frames.send(input.frame())
            } catch (e: Exception) {
                frames.close(e as? AcpException ?: AcpException(AcpFailure.IO))
            }
        }
        pumps.launch {
            for ((bytes, sent) in writes) {
                try {
                    process.stdin.write(bytes)
                    process.stdin.flush()
                    sent.complete(true)
                } catch (_: Exception) {
                    sent.complete(false)
                    writes.close()
                    break
                }
            }
        }
    }

    private fun InputStream.frame(): JsonObject {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val byte = read()
            if (byte == -1) disconnected()
            if (byte == 10) break
            if (bytes.size() >= MAX_FRAME) invalid()
            bytes.write(byte)
        }
        return try {
            val line = bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
            Json.parseToJsonElement(line).jsonObject.takeIf { it.string("jsonrpc") == "2.0" } ?: invalid()
        } catch (_: Exception) {
            invalid()
        }
    }

    suspend fun send(frame: JsonObject) {
        val bytes = "$frame\n".encodeToByteArray()
        if (bytes.size > MAX_FRAME) invalid()
        val sent = CompletableDeferred<Boolean>()
        if (!writes.trySend(Write(bytes, sent)).isSuccess) disconnected()
        if (withTimeoutOrNull(5000) { sent.await() } != true) disconnected()
    }

    suspend fun request(method: String, params: JsonObject): JsonPrimitive {
        val id = nextId++
        send(rpc(method, params, id))
        return JsonPrimitive(id)
    }

    companion object {
        suspend fun <T> connect(open: () -> WorkspaceStdio, block: suspend (AcpSessionTransport) -> T): T =
            withContext(Dispatchers.IO) {
                val process = try { open() } catch (_: Exception) { disconnected() }
                val connection = AcpSessionTransport(process)
                try {
                    connection.start()
                    block(connection)
                } finally {
                    withContext(NonCancellable) {
                        connection.writes.close()
                        connection.pumps.cancel()
                        try { process.close() } catch (_: Exception) { /* channel already gone */ }
                    }
                }
            }
    }
}
