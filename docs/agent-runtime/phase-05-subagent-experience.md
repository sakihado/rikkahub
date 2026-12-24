# Agent-05 · 子代理体验（节点 C）

[总纲](../agent-runtime-plan.md) · 从 [Agent-04 交接](phase-04-subagent-runtime.md) 继续。只在 `feat/agent-runtime` 工作，先确认远端 verify 与桌面主线进度。

- **05A 先做数据层**：以 `DelegationStamp.runId` 和父运行关联任务，区分持久结果与进程内活动，提供有界状态流、进度、来源与用户可用操作。进程重启不伪造轨迹。保持 `ConversationSession` 单写者、首个模型请求前持久化屏障和原审批链路。验证并发任务隔离、取消、页面重入、释放和旧消息兼容。
- **05B 已接入 UI-04**：复用 UI-02 时间线和现有工具卡片扩展点，不新增父消息 Part 类型。提供任务摘要、停止、详情、用量与来源定位；重组、滚动、历史回放均不得触发真实执行。
- 06A/B 已接入 UI-03。05B 接入时沿用 `ChatService` 的任务观察与停止接口，不恢复旧的助手切换行为。不做 ACP、后台自治、可写或递归代理。真机/在线测试未获授权不擅自消耗模型额度。

## 05A 交接（不是节点 C 验收）

- `37e6fcc1`：`ConversationSession` 持有 `SubagentActivities`，仅本地后端通过协程上下文传入。每会话保留最近 8 个运行，每运行最多 32 条步骤/工具事件；不保留内部参数、正文或推理，替换/释放会话时清空。
- `ChatService.observeSubagentTask(conversationId, parentId, partIndex)` 只观察有效分支的已提交父工具与对应活动，不创建会话。`stopSubagent(conversationId, parentId, runId)` 只取消该次子请求的作用域，重复或过期操作拒绝。子任务返回与父工具结算分开；历史没有实时记录时不提供停止，不把 `outcomeUnknown` 当成功。
- 定向检查：SubagentActivities 5、SubagentRuntime 9、ConversationSessionManager 6、TurnEngine 8，通过 28 项。覆盖真实回合双任务审批/单停、父取消、替换、重订阅、持久结果校验和有界保留。`02494b7b` 合入 `641d6005`。专用卡片见下方 05B；[06A/B 与合并后验证记录](phase-06-execution-handoff.md)。

## 05B 交接 · 时间线与控制面板

- `b177db11` 合入 UI-04 `8310073c`；`c8d2a912` 实现 05B；`e835db88` 单向合入 `0830659f`，含 UI-05 第一批及空白文本分组修复。仅在 `feat/agent-runtime` 交付。
- 卡片与文本样式都按原始 Part 索引单列带本地委派标记的步骤。审批仍走现有入口；显示任务、范围、目标模型和额外计费提示。运行中可观察步骤、工具和用量，停止操作绑定会话、父回复与运行 ID；任务返回和父结果提交仍是两个阶段。
- `SubagentCard` 复用工具详情面板；已完成记录默认不订阅活动流，历史没有活动时不伪造轨迹。`ChatList` 只在交互宿主注入 `SubagentControls`。控制面板的本地工具项显示委派设置与目标，助手配置继续使用原入口。
- 来源按需打开。网页使用校验过的公开 HTTP(S) 引用；本地路径可复制。`SubagentSource` 仅按用户点击从当前分支核对已存引用、授权子目录、LOCAL 工作区标记及读取权限；旧记录无标记不能直接预览。显示的是当前文件，最多 7 行、每行 320 字符，不是历史快照。预览不自动执行工具，不写入对话。
- [联合验收](acceptance.md)：API 35 实际执行审批、非尾部单停、结果详情与按需预览测试，另有本地运行时、权限及投影测试。未将模拟器结果当作真实设备或在线模型验收。
