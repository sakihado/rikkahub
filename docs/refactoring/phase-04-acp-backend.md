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

## 4. 04C · 会话绑定与 `session/load` 朴素恢复

**SHOULD**：在 `ConversationConfig` 可选扩展字段保存最小 `AcpSessionBinding`（如 `backendId`、`remoteSessionId`、`workspaceFingerprint` 与最后一致的本地分支/尾消息标识）。旧会话缺字段仍走本地模型路径；不保存凭据、旧 RPC 许可或活跃执行句柄；分叉默认不继承可写远端绑定。

**MUST（朴素恢复，删除复杂历史对账与补尾）**：按总纲 §0 P1 局部降级原则，`session/load` 一律采用**朴素恢复策略**，**禁止构建历史前缀对账引擎或未落盘尾部自动补齐逻辑**：

1. **能简单确认一致才恢复**：仅当 `agentCapabilities.loadSession == true`，且本地记录的 `backendId`、`remoteSessionId`、`workspaceFingerprint` 与当前选中分支尾消息标识完全匹配（期间未发生本地编辑、删除、切分支、排除变更或中断未决轮次）时，才调用 `session/load` 续接远端会话。
2. **回放零副作用、零改树**：`session/load` 期间远端发回的历史回放帧仅做静默吸收以确认加载完成，绝不触发本地审批、工具执行、通知、计费，也不向本地消息树追加或合并任何补尾内容。
3. **任何不一致、不支持或异常直接降级**：凡遇 Agent 不支持 `loadSession`、本地分支/历史/工作区已变动、前次生成异常中断导致一致性不明、远端会话丢失、超时或协议报错，**一律保留本地已有聊天历史不变、立即使旧远端绑定失效，并清晰提示用户新建远端会话**。

## 5. 验收、回滚与交接

### 阶段收口真机抽检 · [抽检手册](acceptance.md)

- **中间子批次免真机门禁**：04A–04C 开发期间使用可控假进程与 00 的 A1–A8 协议轨迹在本地 `fast-check` 验证推进。
- **Phase 04 收口抽检**：阶段收口时在目标工作区抽跑 [E2E-ACP-001](acceptance.md#e2e-acp-001)（验证真实外部 CLI 的普通问答、审批允许/拒绝、Stop 及不支持/不一致时提示新建远端会话的朴素降级），并顺带确认本地模型会话普通发送仍正常。

### 独立检查与收口

- [ ] 真实 Adapter 通过 00 的 A1–A8 轨迹回放，覆盖无权限请求的 `pending` 状态、审批响应 `optionId` 映射、审批与 Stop 竞态、进程退出与迟到帧隔离；远端同名工具本地执行数为零。
- [ ] `04C` 朴素恢复验证：简单一致时可正常 `session/load` 续聊且本地消息不重复；任何不一致、不支持 `loadSession` 或加载失败时，本地历史完好保留并提示新建远端会话（无自动补尾代码）。
- [ ] 收口时在隔离工作区完成一次真实 CLI 烟雾/抽检记录。

```bash
./tools/fast-check.sh app --tests '*Acp*'
./tools/fast-check.sh pre-push
```

若测试放在 AI 则另跑 `ai`；触及工作区补 `:workspace:test`，双端改动改用 `pre-push --with-web`。回滚先停新请求并关闭活跃传输，禁用 ACP 入口；保留镜像消息的可读性与所有权保护。不要回退到会把远端工具视为本地待执行的版本。

### 最新交接

- 最近完成 / 提交：无；协议示例为合成数据，未声称真实接入。
- 待验证：协商版本、首个 CLI 与工作区组合、A1–A8 运行结果、恢复能力。
- 下一步：对照 02/03 实际接口和可用的双向 stdio，先用可控进程完成 04A。
