# Agent-06 · 本地执行目标与上下文交接

[总纲](../agent-runtime-plan.md) · 06A/B 已通过本地门禁。05B 已接入 UI-04，[节点 C/D 联合验收](acceptance.md)。

- **06A**：主对话、压缩与子任务复用本地目标解析；保留会话快照、供应商覆盖与显式指定模型失效时的区别。目标不授予工具或工作区权限。
- 主回合已有 `conversation_history` 按需获取只读交接，复用选中分支、重生成范围、上下文排除和检查点。输出有界历史数据，标明中断、未知、委派结果和证据。不逐条重发、重放、补全、请求模型或修改原对话。不向子代理自动注入。
- **06B**：沿用 UI-03 的 Project、Assistant 与 ConversationConfig。普通切换不强制压缩；对话分叉不回滚文件。禁止预建 ACP 适配层。

## 06A 交接（不是节点 D 验收）

- `892a4035`：`Settings.localTarget` 为主回合、压缩和委派解析 `LocalExecutionTarget`；显式子模型失效不回退。历史裁剪把 `delegate_task` 当作可能计费的历史操作，提示按引用读取，不要重跑。
- 本地主回合通过 `conversation_history(action="handoff")` 按需获取只读 JSON。`ContextHistory.recallBranch` 限制重生成范围，`ConversationHandoff` 复用已提交分支、有效检查点、正文摘要和工具原始坐标，同时遵守回合开始与当前排除规则。优先保留结果未知操作；不复制命令、完整工具输出或子轨迹，已裁剪的子任务只移交状态与引用。模型正常切换不自动调用。
- 输出默认最多 12,000 个 UTF-16 单元（含 JSON 转义），最多 40 条记录；近期证据从最近 64 条可见消息、最多 512 个 Part 中选取，超限用 `truncated` 标示。该上限不代表分支检查点校验只访问最近 64 条消息。
- 定向测试 46 项通过（含 9 项交接测试）。`79499102` 单向合入 `origin/main` 的 `8b691812`，无冲突。合并后 `FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push` 通过：AI 354、App 核心 538、Workspace 76，共 968 项，零跳过、失败或错误；含增量复用。记录 `.git/fast-check-logs/20261224T013033Z-pre-push.grGepB/result.txt`。远端 `verify` 以开发分支推送 SHA 的回执为准。
- `cf1ebf48` 的远端 verify `51483754423` 已确认成功。

## 06B 交接 · Project 会话环境

- `3e2ec711` 单向合入 UI-03 `1f591d21`，解决 `ChatService` 与中英文资源冲突，保留主线订阅语义和子任务控制。沿用主线 Room 38→39，无独立迁移。`0e3c95de` 接入 `LocalTurnScope`，只在 `feat/agent-runtime` 交付。
- 新建会话使用 UI-03 的环境快照；移动或移出项目只改归属，不改变已固定的模型、工作区和补充规则。项目规则走父模型系统提示，不自动复制到交接 JSON 或子模型。目录仅在工作区就绪且当前布局允许时返回；查询后重取已提交分支，遵守开始时和当前的排除规则。
- 校验运行中的环境与审批重建时的委派范围。规则、工作区、宿主授权或会话身份变化会阻止沿用旧委派；单纯移动不会。分叉保留已提交的子任务结果和引用，不能沿用原分支的授权或停止句柄；不会回滚工作区。
- `resources`、38 项定向测试及 `FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push --with-web` 通过。完整门禁：AI 354、App 核心 549、Workspace 76、Web 5，共 984 项，零跳过、失败或错误，含增量复用；定向测试不重复计入。日志 `.git/fast-check-logs/20261224T133028Z-pre-push.0FKNkj/result.txt`。远端 verify 按开发分支最终 SHA 核对。
- [05B](phase-05-subagent-experience.md) 已完成并在 `e835db88` 联合回归。06B 远端 `verify` 为 `51596056641`。本轮止于 Agent-06；后续真机、在线验收和回主线分别确认，不启动 ACP。
