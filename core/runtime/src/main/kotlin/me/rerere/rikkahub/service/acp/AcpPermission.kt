package me.rerere.rikkahub.service.acp

import kotlinx.coroutines.CompletableDeferred

/** Immutable review data, deliberately without an RPC id, connection or response callback. */
class AcpPermission(
    val toolCallId: String,
    val title: String,
    val detail: String,
    val options: List<Option>,
) {
    data class Option(val id: String, val kind: String, val name: String)
}

/** Per execution, owned by the sink. Replacing a card retires its pending answer. */
internal class AcpReview {
    private var current: AcpPermission? = null
    private var answer: CompletableDeferred<AcpPermission.Option>? = null

    @Synchronized fun offer(request: AcpPermission?): kotlinx.coroutines.Deferred<AcpPermission.Option>? {
        if (request !== current) {
            answer?.cancel()
            current = request
            answer = request?.let { CompletableDeferred() }
        }
        return answer
    }

    @Synchronized fun pending(request: AcpPermission) = request === current && answer?.isActive == true

    @Synchronized fun select(request: AcpPermission, option: AcpPermission.Option): Boolean =
        request === current && request.options.any { it === option } && answer?.complete(option) == true
}

enum class AcpFailure(val description: String) {
    AUTH("ACP 未认证，请在工作区终端完成 CLI 登录后新建远端会话"),
    VERSION("外部 Agent 不支持 ACP v1"),
    IO("ACP 连接中断或超时，请检查工作区 /usr/local/bin/rikka-acp"),
    PROTOCOL("ACP 消息格式无效"),
    RESET("远端会话不可续接。已保留本地记录，请在 ACP 设置中新建远端会话"),
    WORKSPACE("ACP 仅支持已就绪且关闭宿主访问的本地 Rootfs 工作区"),
    TEXT("ACP 仅支持新的纯文本消息，不支持附件、续写或重新生成"),
}

class AcpException(val kind: AcpFailure) : Exception(kind.description)
