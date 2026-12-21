# Phase 04 · ACP 外部 Agent 垂直接入

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md) · 复用：[00 的 A1–A8](phase-00-baseline.md)

**当前批次：04A · 等待执行内核与工具归属验收。** 先让一个明确选择的外部 Agent 在一个支持的工作区完成真实一轮，再扩大覆盖。若第二个实现暴露本地专属假设，只修最小公共边界。

## 1. 范围与依据

**MUST**：外部 Agent 拥有自己的 Agent 循环；RikkaHub 拥有产品会话、授权 UI 和持久化。不能把 ACP 塞进 `ProviderSetting`、运行本地 `AgentLoop` 代管远端工具，或把远程 session 当本地数据库。首版不要求实现全部客户端桥接能力、所有终端方式、通用插件市场或远端历史编辑。

源码从 02 实际 `TurnBackend`、Reducer 与终态入口，03 所有者检查与工作区快照，App 的 `data/model/{ConversationConfig,ConversationFork,ConversationMessages}.kt`、`service/{ChatService,ConversationAction,DebugApproval}.kt`、`web/routes/ConversationRoutes.kt` 追踪。核实 `workspace/src/main/java/me/rerere/workspace/` 的 `ProotShellRunner.kt`、`ProotTermination.kt`、`ssh/{SshShell,SshConnection}.kt` 和真实 stdin/stdout/stderr 能力。现有交互终端或一次性 shell 命令不等于可双向通信的 stdio 传输。下述 ACP 类名均为目标职责。

协议以实施时协商版本为准。基线参考官方 ACP v1：[Initialization](https://agentclientprotocol.com/protocol/initialization)、[Session Setup](https://agentclientprotocol.com/protocol/session-setup)、[Prompt Turn](https://agentclientprotocol.com/protocol/prompt-turn)、[Tool Calls](https://agentclientprotocol.com/protocol/tool-calls)、[Transports](https://agentclientprotocol.com/protocol/transports)。保存测试使用的版本、能力和 Agent 版本，区分规范、特定实现观察和本地策略。

## 2. 04A · 建连、发起与取消

**SHOULD**：将进程/连接与 JSON-RPC 分帧交给 `AcpSessionTransport`，消息归并交给 `AcpMessageAssembler`，生命周期交给 `AcpBackend`。固定测试进程优先，随后做最小真实接入。不可为了跑通而开通未实现的文件、终端或宿主权限。

1. 明确后端选择和启动条件：由用户配置的 backend 与已绑定工作区决定进程、cwd 和许可环境；不把对话内容当启动命令，不把全局凭据透传给进程。会话级选择不污染助手或其他会话。LOCAL 与 SSH 分别验证，未支持的组合显式禁用。
2. stdio 使用 UTF-8、逐行完整 JSON-RPC 消息，stdout 只读协议，stderr 单独有界处理和脱敏。串行写、持续读，区分请求、响应、通知与双向请求 ID；等待用户审批不能阻塞接收取消/更新。断流、无效帧、超时、进程退出和关闭必须结束相应等待者，不把错误输出当正文。
3. `initialize` 协商版本和能力，**握手成功不代表登录**。按能力建立 `session/new` 或加载已有绑定。识别协议认证错误（例如 `-32000`）与版本不匹配、方法不支持、传输失败，给出不同恢复提示。认证失败不伪造远端会话、不无限重试。
4. `session/prompt` 请求期间持续归约 `session/update` 通知。以 `params.update.sessionUpdate` 区分事件，`sessionId`、本地 `turnId`、连接代次与 JSON-RPC ID 各自独立；只接受当前绑定所属事件。`agent_message_chunk`、`agent_thought_chunk` 按顺序组装富 Part，保留可支持的内容，未知可选内容安全降级，不伪造本地模型签名。
5. Stop 发送 `session/cancel` 通知，撤销本轮未决权限，处理待决 prompt 的结束/超时并回收所有权。取消后忽略旧输出，不能将取消报告为新成功。若无法确认旧轮已结束，不允许把同一连接的迟到帧分配给下一轮。强制关闭仅针对本轮拥有的资源，不能杀掉共享 SSH 连接的其他用户任务。

## 3. 04B · 镜像工具、响应审批、确认终态

| 收到的信号 | 产品行为（MUST） |
| --- | --- |
| `tool_call` 与 `tool_call_update` | 在所属远端会话与轮次内按 `toolCallId` 定位同一个 Part。部分更新合并提供的字段，保留未提供的输入/标题/结果；重复状态不增块。旧轮同名 ID 不串写。 |
| `pending` / `in_progress` | 都只是工具状态。允许参数尚未完成、状态回摆。**没有权限请求就没有客户端审批决定**；不能据此开始本地执行。 |
| `session/request_permission` | 独立的 Agent → Client 请求。绑定连接代次、session、原始 RPC ID、工具 ID 与实际 `options`，只对该活跃请求显示可选决定。UI 不得构造未提供的选项。 |
| 用户允许或拒绝 | 用原始 JSON-RPC ID 回复一次；`outcome=selected`，`optionId` 取所选对象的实际 ID，不能把 `allow_once` / `reject_once` 的 kind 当成固定 ID。用户拒绝不等于启动本地工具。 |
| 用户取消本轮 | 对仍有效的未决权限请求回复 `outcome=cancelled`，清卡；连接已断则本地失效，不在新连接重送旧答复。迟到点击不能影响下一轮。 |
| 工具失败、拒绝后 `end_turn` | 保存真实状态。`end_turn` 只说明该轮结束，不证明工具成功。允许只有工具块而无助手正文；不得补造成功输出。 |

**示例（合成，仅用于检验 ID 的区别）**：工具 ID 为 `tool-7`，权限请求 ID 为数字 `42`，所选选项的 kind 为 `reject_once`，实际 `optionId` 为 `choice-b`。回复应是：

```json
{"jsonrpc":"2.0","id":42,"result":{"outcome":{"outcome":"selected","optionId":"choice-b"}}}
```

`ACP_REMOTE_AGENT` 永远只镜像，不能用本地工具“补结果”。`ACP_CLIENT_BRIDGE` 仅在已协商的真实客户端请求下独立门控、执行和确认。审批卡与选项不能继承普通本地授权或跨会话调试租约。确认/取消竞态只能有一个响应。断连后未知副作用保持未知，不能用重发 prompt 探测结果。

## 4. 04C · 绑定、对账与冲突

**SHOULD**：在 `ConversationConfig` 可选扩展字段保存 `AcpSessionBinding`：`backendId`、`remoteSessionId`、`lastAcknowledgedTurnId`、`workspaceFingerprint`、`createdAtMs`、`updatedAtMs`。旧会话缺字段仍是本地路径。只在完成验证与本地提交后推进确认点；不保存凭据、旧 RPC 许可或活跃执行句柄。分叉默认不共享可写远端绑定。

**MUST**：`session/load` 只有在 `agentCapabilities.loadSession` 为真且本地绑定可信时才能使用。没有该能力不能假设可恢复；保留本地记录，说明远端上下文不可复原，按用户决定重建。不要依赖远端一定提供本地的 turnId。

1. 校验 backend、工作区身份与当前有效分支；用户编辑、删除、切分支、排除消息或换环境后若无法证明一致，先失效。新会话投影只能使用当前允许内容，不能把被排除历史再次发出。
2. 加载期间隔离回放，收集 `user_message_chunk`、正文、思考、工具状态和失败记录。回放不驱动真实审批、工具、通知、用量、标题或记忆；不把输出直接追加到本地树。
3. 对照已确认前缀、轮次、工具 ID 和稳定内容，定位可证明的未落盘尾部。完全相同零写入；只缺尾则经宿主一次性补齐并推进确认点；顺序冲突、重复文本无法定位或证据不足则放弃自动合并，保留原树、失效绑定、提示重建。再次执行对账必须幂等。

## 5. 验收、回滚与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **04A–C 必验**：按实际启用的 CLI 与工作区，用 [E2E-ACP-001](acceptance.md#e2e-acp-001) 分别记录普通生成、审批允许/拒绝、停止、加载或无加载能力的降级。在 04 收口加 [E2E-RUN-001](acceptance.md#e2e-run-001)，确认切回本地后端的普通入口仍可用。
- 外部会话若尚无可关联的诊断视图，不新增远程权限、不用本地请求视图替代。将盲区及对应卡状态列出，由真实 CLI、目标界面和 A1–A8 独立核对；替代验收须按手册确认。

### 独立检查与收口

- [ ] 真实 Adapter 驱动 00 的 A1–A8，另外覆盖跨连接重复 RPC ID、`pending` 无权限请求、重复点击、审批与 Stop 同时发生、进程退出、迟到帧、工具 ID 跨轮重复。本地远端同名工具执行数为零。
- [ ] 两次加载后消息、分支、工具及用量不重复；不支持加载、冲突或失联均能继续访问本地历史。打断写入后不推进确认点，重连不重派。
- [ ] 在获准的隔离工作区，用真实 CLI 手验发问、审批允许/拒绝、Stop、重连或不支持加载时的降级。记录已验平台与未支持平台，不以合成轨迹冒充真机。

```bash
./tools/fast-check.sh app --tests '*Acp*'
./tools/fast-check.sh pre-push
```

若测试放在 AI 则另跑 `ai`；触及工作区补 `:workspace:test`，双端改动改用 `pre-push --with-web`。回滚先停新请求并关闭活跃传输，禁用 ACP 入口；保留镜像消息的可读性与所有权保护。不要回退到会把远端工具视为本地待执行的版本。

### 最新交接

- 最近完成 / 提交：无；协议示例为合成数据，未声称真实接入。
- 待验证：协商版本、首个 CLI 与工作区组合、A1–A8 运行结果、恢复能力。
- 下一步：对照 02/03 实际接口和可用的双向 stdio，先用可控进程完成 04A。
