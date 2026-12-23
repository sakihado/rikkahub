# Agent-03 · 原生只读检索

[总纲](../agent-runtime-plan.md) · 节点 A 最后一批，基线 `94e8edfa`。

- 仅 LOCAL 的 `/workspace` 文件区；不搜索 Rootfs、其他挂载、链接或 SSH，不提供通用命令与正则。沿用 `workspace_read_file` 审批与动态绑定。SSH 现有 SFTP 接口不提供本工具要求的有界遍历，暂不注册。
- `workspace_list_files`：目录与文件名过滤，可递归；`workspace_search`：UTF-8 字面量行搜索。返回绝对工作区路径、行号、片段及截断/跳过提示，缩小目录或过滤条件后重试。
- 验证：路径、软链接、挂载、文件类型、异常编码、大目录、超长行、取消、预算与门控。执行 `:workspace:test` 与无过滤 `pre-push`。

### 最新交接

- 里程碑 A：`feat/agent-runtime`。01 `3f814140`（技能、会话搜索），02 `94e8edfa`（三槽只读调度），03 `39f1df80`（本地文件发现与字面量检索）。
- `0565e57a` 单向合入 `origin/main` 的 `a02ca1f5`，测试清单自动合并；未推 main，未改 ACP 或 Room。分支 HEAD 以 `git log` 为准。
- 合并前 `:workspace:test` 与 `pre-push` 通过；合并后 `FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push` 通过。JUnit 报告 AI 352、App 核心 474、工作区 75，零失败/错误/跳过。含增量复用，不等同于全仓、真机或在线验收。
- 首版搜索上限：20,000 个目录项、24 MiB、单文件 512 KiB、5 秒协作式预算、100 条结果；旧工作区限制可进一步收紧。SSH 不注册新检索工具，原有工具照常。
- 待验：真实设备多工具进度、Stop/续跑、读取审批与目录搜索，在线搜索服务限流；未调用付费 API。CI 按分支 tip SHA 单独查 verify，不从本地结果推断。
- 下一步：[Agent-04](phase-04-subagent-runtime.md)。注意批调度不等于委派调度，非尾部工具可乱序完成。
