# Agent 能力增强 · 独立开发线

基线 `ba58cfd6`，分支 `feat/agent-runtime`。[里程碑 B](agent-runtime/phase-04-subagent-runtime.md) 本地门禁通过，真机待验。[05A](agent-runtime/phase-05-subagent-experience.md) 和 [06A/B](agent-runtime/phase-06-execution-handoff.md) 已通过本地门禁。剩余 05B 等 UI-04；节点 C/D 尚未完成产品验收。
本线重新开放[原基座计划](architecture-refactoring-plan.md)暂缓的轻量 typedTool、工具并发和本地子代理，保留其余不变量。不是原 Phase 06 ACP 施工单。先读 `AGENTS.md`、`../LOCAL_BUILD.md`、`tools/FAST_CHECK.md` 和当前施工单，按真实源码执行。

| 阶段 | 交付 | 节点 |
|---|---|---|
| 01 | [已验证](agent-runtime/phase-01-typed-tools.md) · 类型化参数和扁平 Schema 辅助，少量试点；保留手写与动态工具 | A |
| 02 | [已验证](agent-runtime/phase-02-parallel-tools.md) · 同步审批后连续只读分组，限并发，独占屏障，单写者逐项提交 | A |
| 03 | [已验证](agent-runtime/phase-03-workspace-search.md) · 工作区原生目录与内容检索，权限、输出、内存和取消有界 | A |
| 04 | [本地已验证](agent-runtime/phase-04-subagent-runtime.md) · 主代理同步委派；独立 runAgent、模型、上下文与只读工具，深度 1、限并发与共享预算 | B |
| 05 | A 已验证：活动、结果投影及单任务停止；B 待 UI-04：工具卡片、详情、来源、停止与角色配置 | C |
| 06 | [A/B 本地已验证](agent-runtime/phase-06-execution-handoff.md) · 本地执行目标、有界交接、有效分支与 Project 会话快照 | D |

## 实施约束

- `ConversationSession` 单一事实源；preview 不落盘，检查点单写者。保留 `ApprovalGate`、整批审批、写前 `outcomeUnknown`、已提交结果不重跑、工作区动态授权。只读、可并发、代理能力、审批和 owner 各自独立；非本地镜像零本地派发。
- 子代理是独立任务，不新建普通聊天，不复制父历史、记忆、MCP 或宿主权限。父授权 ∩ 角色 ∩ 任务 ∩ 实时环境；默认禁写、Shell、递归。取消向下传播，不静默重跑计费委派。父工具只存有界结果与来源，活动轨迹独立；复用现有归档，不建辅助库或 GC。
- 交接从有效分支、既有压缩、近期消息、文件引用和执行事实派生。标明不确定结果，不把历史当指令、不重放、不改原会话。执行身份、工具所有权、任务身份和工作环境分开。未来 ACP 与本地后端平级，复用产品体验与 PRoot；本线不实现或修改 ACP。
- [桌面 UI 主线](ui-refactoring-plan.md)负责时间线、配置页、Project 和 Room 38→39。工具可乱序完成但 Part 不换位。06B 已复用 UI-03；05B 等 UI-04 定型。不建双轨 UI，不争用迁移；安装前核查数据库版本。
- 只推开发分支。里程碑及产品集成前检查 `origin/main`，单向 merge，不重写历史；回主线须用户确认。每阶段更新施工单交接，记录验证与待验。按仓库门禁实跑，无授权不调用付费模型。节点 D 后停止。
