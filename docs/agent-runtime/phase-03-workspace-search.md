# Agent-03 · 原生只读检索

[总纲](../agent-runtime-plan.md) · 节点 A 最后一批，基线 `94e8edfa`。

- 仅 LOCAL 的 `/workspace` 文件区；不搜索 Rootfs、其他挂载、链接或 SSH，不提供通用命令与正则。沿用 `workspace_read_file` 审批与动态绑定。SSH 现有 SFTP 接口不提供本工具要求的有界遍历，暂不注册。
- `workspace_list_files`：目录与文件名过滤，可递归；`workspace_search`：UTF-8 字面量行搜索。返回绝对工作区路径、行号、片段及截断/跳过提示，缩小目录或过滤条件后重试。
- 验证：路径、软链接、挂载、文件类型、异常编码、大目录、超长行、取消、预算与门控。执行 `:workspace:test` 与无过滤 `pre-push`。
