package me.rerere.ai.provider

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 客户端兼容特征的唯一版本与常量维护入口。
 * 后续跟进上游官方客户端版本升级时，只需更新此处的版本常量。
 */
object ClientCompatVersions {
    const val CODEX_CLI = "0.174.0"
    const val CLAUDE_CODE_CLI = "2.1.351"
    const val ANTIGRAVITY_HUB = "2.40.0"
    const val DSH = "0.3.0"
}

/**
 * API Key 渠道的客户端兼容画像（Client Compatibility Profile）。
 */
@Serializable
enum class ClientCompatProfile {
    @SerialName("none")
    NONE,

    @SerialName("codex")
    CODEX,

    @SerialName("claude_code")
    CLAUDE_CODE,

    @SerialName("antigravity")
    ANTIGRAVITY,

    @SerialName("dsh")
    DSH,
}

object ClientCompatRegistry {
    const val CODEX_ORIGINATOR = "codex_cli_rs"
    const val CLAUDE_CODE_SYSTEM_PROMPT = "You are Claude Code, Anthropic's official CLI for Claude."

    private const val CODEX_UA_SUFFIX = "(Mac OS 26.5.0; arm64) iTerm.app/3.6.10"
    private const val ANTIGRAVITY_UA_SUFFIX = "darwin/arm64"
    private const val DSH_REPO_URL = "https://github.com/deepseek-ai/deepseek-harness"
    private const val CLAUDE_CODE_BETAS = "claude-code-20250219,interleaved-thinking-2025-05-14"
    private const val STAINLESS_PACKAGE_VERSION = "0.70.0"
    private const val STAINLESS_RUNTIME_VERSION = "v24.3.0"

    val openAiOptions = listOf(ClientCompatProfile.NONE, ClientCompatProfile.CODEX, ClientCompatProfile.DSH)
    val claudeOptions = listOf(ClientCompatProfile.NONE, ClientCompatProfile.CLAUDE_CODE, ClientCompatProfile.DSH)
    val googleOptions = listOf(ClientCompatProfile.NONE, ClientCompatProfile.ANTIGRAVITY, ClientCompatProfile.DSH)

    fun userAgentFor(profile: ClientCompatProfile): String? = when (profile) {
        ClientCompatProfile.NONE -> null
        ClientCompatProfile.CODEX -> "$CODEX_ORIGINATOR/${ClientCompatVersions.CODEX_CLI} $CODEX_UA_SUFFIX"
        ClientCompatProfile.CLAUDE_CODE -> "claude-cli/${ClientCompatVersions.CLAUDE_CODE_CLI} (external, cli)"
        ClientCompatProfile.ANTIGRAVITY -> "antigravity/hub/${ClientCompatVersions.ANTIGRAVITY_HUB} $ANTIGRAVITY_UA_SUFFIX"
        ClientCompatProfile.DSH -> "deepseek-harness/${ClientCompatVersions.DSH} (+$DSH_REPO_URL) dsh-profile/desktop"
    }

    /**
     * 生成与请求会话无关的静态客户端标识头（用于对话、模型列表、文件上传、额度查询等所有出站请求）。
     * [effectiveHeaders] 按实际连接合并：Google 模拟固定身份，其余连接允许自定义头覆盖。
     */
    fun staticHeadersFor(profile: ClientCompatProfile): List<CustomHeader> = when (profile) {
        ClientCompatProfile.NONE -> emptyList()
        ClientCompatProfile.CODEX -> listOf(
            CustomHeader("User-Agent", checkNotNull(userAgentFor(profile))),
            CustomHeader("originator", CODEX_ORIGINATOR),
            CustomHeader("version", ClientCompatVersions.CODEX_CLI),
        )
        ClientCompatProfile.CLAUDE_CODE -> listOf(
            CustomHeader("User-Agent", checkNotNull(userAgentFor(profile))),
            CustomHeader("x-app", "cli"),
            CustomHeader("anthropic-beta", CLAUDE_CODE_BETAS),
            CustomHeader("anthropic-dangerous-direct-browser-access", "true"),
            CustomHeader("x-stainless-lang", "js"),
            CustomHeader("x-stainless-package-version", STAINLESS_PACKAGE_VERSION),
            CustomHeader("x-stainless-os", "MacOS"),
            CustomHeader("x-stainless-arch", "arm64"),
            CustomHeader("x-stainless-runtime", "node"),
            CustomHeader("x-stainless-runtime-version", STAINLESS_RUNTIME_VERSION),
        )
        ClientCompatProfile.ANTIGRAVITY,
        ClientCompatProfile.DSH -> listOf(
            CustomHeader("User-Agent", checkNotNull(userAgentFor(profile))),
        )
    }

    /**
     * 生成与当前对话 sessionId 绑定的会话头。
     * 若渠道/模型 customHeaders 已显式覆盖同名头，调用方保留用户覆盖值。
     */
    fun sessionHeadersFor(setting: ProviderSetting, sessionId: String?): List<CustomHeader> =
        when (setting.activeClientCompat) {
            ClientCompatProfile.NONE,
            ClientCompatProfile.ANTIGRAVITY,
            ClientCompatProfile.DSH -> emptyList()
            ClientCompatProfile.CODEX -> sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                listOf(CustomHeader("session-id", it))
            }.orEmpty()
            ClientCompatProfile.CLAUDE_CODE -> listOf(
                CustomHeader("x-claude-code-session-id", resolveClaudeCodeSessionId(setting.id, sessionId)),
            )
        }

    fun resolveClaudeCodeSessionId(providerId: Uuid, sessionId: String?): String =
        sessionId?.trim()?.takeIf { it.isNotEmpty() }
            ?: deterministicUuid("claude-code-session:$providerId")

    /**
     * 生成 Claude Code 规范的 `metadata.user_id`：
     * `user_<64-hex>_account_<uuid>_session_<sessionUuid>`
     * 基于渠道 UUID 派生稳定的伪匿名哈希与账号 UUID，不暴露设备真实信息且同一渠道跨重启保持粘性。
     */
    fun claudeCodeMetadataUserId(providerId: Uuid, sessionId: String?): String {
        val deviceHash = sha256Hex("claude-code-device:$providerId")
        val accountUuid = deterministicUuid("claude-code-account:$providerId")
        val sessionToken = resolveClaudeCodeSessionId(providerId, sessionId)
        return "user_${deviceHash}_account_${accountUuid}_session_${sessionToken}"
    }

    private fun sha256Hex(seed: String): String =
        MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).toHexString()

    private fun deterministicUuid(seed: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val buf = ByteBuffer.wrap(bytes)
        return Uuid.fromLongs(buf.long, buf.long).toString()
    }
}
