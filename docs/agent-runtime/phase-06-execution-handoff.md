# Agent-06 · 本地执行目标与上下文交接

[总纲](../agent-runtime-plan.md) · 05B 等 UI-04；06B 等 UI-03。两者未完成不能视作节点 C/D 已验收。

- **06A**：主对话、压缩与子任务复用本地目标解析；保留会话快照、供应商覆盖与显式指定模型失效时的区别。目标不授予工具或工作区权限。
- 主回合已有 `conversation_history` 按需获取只读交接，复用选中分支、重生成范围、上下文排除和检查点。输出有界历史数据，标明中断、未知、委派结果和证据。不逐条重发、重放、补全、请求模型或修改原对话。不向子代理自动注入。
- **06B**：等主线 Project、Assistant 与配置结构确定后再集成。普通切换不强制压缩；对话分叉不回滚文件。禁止预建 ACP 适配层。

## 06A 交接（不是节点 D 验收）

- `892a4035`：`Settings.localTarget` 为主回合、压缩和委派解析 `LocalExecutionTarget`；显式子模型失效不回退。历史裁剪把 `delegate_task` 当作可能计费的历史操作，提示按引用读取，不要重跑。
- 本地主回合通过 `conversation_history(action="handoff")` 按需获取只读 JSON。`ContextHistory.recallBranch` 限制重生成范围，`ConversationHandoff` 复用已提交分支、有效检查点、正文摘要和工具原始坐标，同时遵守回合开始与当前排除规则。优先保留结果未知操作；不复制命令、完整工具输出或子轨迹，已裁剪的子任务只移交状态与引用。模型正常切换不自动调用。
- 输出默认最多 12,000 个 UTF-16 单元（含 JSON 转义），最多 40 条记录；近期证据从最近 64 条可见消息、最多 512 个 Part 中选取，超限用 `truncated` 标示。该上限不代表分支检查点校验只访问最近 64 条消息。
- 定向测试 46 项通过（含 9 项交接测试）。`79499102` 单向合入 `origin/main` 的 `8b691812`，无冲突。合并后 `FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push` 通过：AI 354、App 核心 538、Workspace 76，共 968 项，零跳过、失败或错误；含增量复用。记录 `.git/fast-check-logs/20261224T013033Z-pre-push.grGepB/result.txt`。远端 `verify` 以开发分支推送 SHA 的回执为准。
- 恢复时先确认开发分支最新 CI 和桌面进度。UI-03 稳定后对接 Project 配置（06B）；UI-04 稳定后接任务卡片、详情与单停（05B）。模拟器、真机、在线模型和进程死亡尚未验收。本批未改 ACP 或 Room，未经确认不回主线。
