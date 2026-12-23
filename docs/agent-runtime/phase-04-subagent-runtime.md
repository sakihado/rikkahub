# Agent-04 · 本地同步委派（节点 B）

[总纲](../agent-runtime-plan.md) · 待开工；先核对分支与 `origin/main`，不要在 main 开发。05B 等桌面 UI-02/04、06B 等 UI-03。ACP 仍不实施。

1. 先读 `AgentLoop`、`AgentRequest`、`MemoryConsolidator`、`ChatRequestFactory`、`ChatToolFactory`、`UsageRecorder` 与当前工作区工具。由 `delegate_task` 调用独立 `runAgent`，不新建普通聊天、不改记忆整理、不复刻推理循环。
2. 从受限角色开始。独立角色、运行 ID、任务输入和模型选择；父授权 ∩ 角色 ∩ 任务 ∩ 实时工作环境。显式组装工具，禁完整父历史、记忆、宿主、跨会话、Shell、写入、手机、未授权 MCP、模型内置越权能力和递归。受阻明确返回，不代批。
3. 深度 1、并行上限 2、共享预算和单任务步数上限，取消下传，失败隔离，保留计费与中断决策；不标成普通可自动重放的只读工具。父消息仅保留有界结果及可追溯来源，子任务轨迹独立，不在父会话重新派发。
4. 用模拟 Provider 验证真实委派闭环、隔离、指定模型、预算与取消、计费和恢复。按仓库门禁验证并仅推开发分支；不擅自消耗付费 API。
