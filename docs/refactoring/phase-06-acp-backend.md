# Phase 06 · ACP 外部 Agent 垂直接入

[返回总纲](../architecture-refactoring-plan.md) · 前置：[02 执行内核](phase-02-turn-engine.md)、[03 工具所有权](phase-03-tool-workspace-runtime.md)、[04 确定性投影](phase-04-prompt-compiler.md) · 夹具：[00 的 A1–A8](phase-00-baseline.md#4-00b-既有行为与请求样本)

**当前批次：06A–06C · 代码门禁已过，节点 4 仅余 ACP 真机验收。** 在彻底净身后的新基座上垂直接入 `AcpBackend`：外部 Agent 进程拥有自己的推理与工具循环，RikkaHub 拥有产品会话、授权 UI 与持久化。**本阶段同时检验新基座成色——接入第二后端时不得侵入修改 `LocalModelBackendAdapter` 与 `AgentLoop` 业务逻辑。**

## 1. 范围与源码入口

参考官方 ACP v1 规范（Initialization / Session Setup / Prompt Turn / Tool Calls / Transports）与仓库离线轨迹夹具 `app/src/test/resources/acp-v1/`。追踪 Phase 02 `TurnEngine` / `TurnBackend`、Phase 03 `ToolExecutionOwner` 与工作区快照、`:workspace` 的 `ProotShellRunner.kt` / `ProotTermination.kt` / `ssh/{SshShell,SshConnection}.kt`（核实真实双向 `stdin/stdout/stderr` 流能力，一次性命令执行器不等于持久 stdio 管道）以及 `ConversationConfig.kt`。

**边界禁令**：严禁把 ACP 塞进 `ProviderSetting` 或借本地 `AgentLoop` 代管远端工具；首版先跑通明确配置的外部 Agent CLI + 已支持工作区组合，未支持的组合显式禁用，不造插件市场或远端历史编辑器。

## 2. 核心正向契约（MUST）

### 06A · 双向 stdio 传输、握手与取消（`AcpSessionTransport` + `AcpBackend`）

1. **进程隔离与分帧**：由会话级选定的 backend 配置与绑定工作区决定启动命令、cwd 与许可环境（不把聊天正文当命令，不透传全局设置凭据）。stdio 采用 UTF-8 逐行 JSON-RPC 2.0 分帧：`stdout` 只读协议帧，`stderr` 独立有界读取并脱敏；串行写、持续读，等待用户点审批期间不得阻塞读取远端取消或状态通知。
2. **握手与认证区分**：`initialize` 协商版本与能力后建立 `session/new`（或按 06C `session/load`）；明确区分协议未认证错误（如 `-32000`）与版本不兼容、传输断流，认证失败直接提示并不伪造空会话或死循环重试。
3. **归约与取消**：`session/prompt` 期间按 `sessionId`、连接代次与本地 `turnId` 顺序归约 `session/update`（`agent_message_chunk`、`agent_thought_chunk` 组装为富 Part，不伪造本地模型思考签名）。用户点 Stop 发送 `session/cancel` 通知，清理本轮未决权限并丢弃旧轮迟到帧；强制终止仅回收本轮所属子进程/通道，不得误杀共享 SSH 连接上的其他任务。

### 06B · 远端工具镜像与权限请求响应

- **纯镜像不本地派发**：`tool_call` 与 `tool_call_update` 一律标记 `owner = ACP_REMOTE_AGENT`，在同轮内按 `toolCallId` 原地合并字段（重复状态不新增块）；`pending` / `in_progress` 仅更新展示状态，**无 `session/request_permission` 请求绝不弹审批卡，更不触发本地工具**。
- **精确权限回复**：收到 Agent → Client 的 `session/request_permission` 时，绑定连接代次、原始 JSON-RPC `id`（兼容数字与字符串 ID）、`toolCallId` 与实际提供的 `options`。用户选择后用原始 RPC `id` 仅回复一次 `{"outcome":{"outcome":"selected","optionId":"<所选实际 optionId>"}}`（严禁把 `allow_once` / `reject_once` 的 `kind` 当固定 `optionId`）；若本轮被取消则对活跃请求回复 `outcome = "cancelled"` 并清卡。
- **真实终态**：工具被拒或失败后收到 `end_turn` 如实落盘终态（允许仅有工具块而无助手正文，严禁补造假成功文本）。

### 06C · 会话绑定与 `session/load` 朴素恢复（禁止造历史对账引擎）

在 `ConversationConfig` 可选字段保存最小 `AcpSessionBinding`（`backendId`、`remoteSessionId`、`workspaceFingerprint`、最后一致的本地选中分支尾消息 ID；分叉默认不继承远端绑定）：
1. **严格一致才续接**：仅当 `agentCapabilities.loadSession == true`，且上述四项绑定指纹与当前本地选中分支完全一致（期间未发生本地编辑、删消息、切分支、上下文排除变更或异常中断未决轮次）时，才调用 `session/load`。
2. **回放静默吸收**：`session/load` 期间远端吐回的历史回放帧仅做静默消费以确认加载完毕，**零本地审批、零工具执行、零计费通知、零消息树追加或补尾修改**。
3. **不一致即失效降级**：凡不支持 `loadSession`、本地历史/分支/工作区已变动、前轮中断一致性不明或远端报错/会话丢失，**一律保留本地已有聊天记录完好不变，立即将旧远端绑定置为失效并提示用户新建远端会话**。

## 3. 刚性验收门禁

- **架构成色与结构硬指标**：
  - [x] 本阶段提交中对 `LocalModelBackendAdapter` 与 `:ai` `AgentLoop` 业务逻辑零侵入修改；代码中无跨端历史前缀对账或自动补尾引擎。
- **定量单测断言与本地集成门禁**：
  - [x] **A1–A8 轨迹全通断言**：真实 `AcpBackend` / Adapter 跑通 `app/src/test/resources/acp-v1/` 全部 9 份协议轨迹（覆盖认证失败、思考交错、重复 `pending`、数字/字符串双向 RPC ID、拒绝无正文终态、取消后迟到帧隔离）。
  - [x] **零本地执行断言**：回放与异常注入全过程中，远端工具触发本地工具表执行的计数恒 `== 0`。
  - [x] **审批与取消竞态断言**：`request_permission` 严格回传所选对象的真实 `optionId`；用户审批点击与 Stop 并发竞态下，同一 RPC 请求仅发出 `1` 条合法 JSON-RPC 响应。
  - [x] **朴素恢复与降级断言**：指纹完全一致时 `session/load` 续聊不产生重复消息；任一本地编辑/切分支/远端错误均直接使旧绑定失效且本地消息树 `100%` 原样保留；`./tools/fast-check.sh :workspace:test` 与 `./tools/fast-check.sh pre-push --with-web` 全绿。
- **节点 4 真机调试验收（合并验收 Phase 05 + Phase 06 · 全方案收官）**：
  - [ ] 打包 `[apk]` 安装后，按 [验收手册](acceptance.md) 跑通 [E2E-WEB-001](acceptance.md#e2e-web-001)（浏览器流式预览与断线重连回退 `snapshot` 双端一致）与 [E2E-ACP-001](acceptance.md#e2e-acp-001)（隔离工作区真实外部 CLI 问答、审批允许/拒绝、Stop 及历史变动后的朴素失效提示），并确认普通本地模型对话正常。

### 最新交接

- **已安装构建**：用户确认 `72db5aab` · [Release Run 51268758633](https://github.com/sakihado/rikkahub/actions/runs/51268758633)；后续文档提交不改变 APK。
- **代码门禁 PASS**：`:workspace:test`、无筛选 `pre-push --with-web` 通过。9 份轨迹、30 轮审批与 Stop 竞态、同名本地工具零执行及失效保留原树均有回归。
- **E2E-WEB-001 · PASS**：用户确认浏览器流式输出顺畅，中途刷新后继续，单份回复、无旧预览，Android/Web 终态一致。新连接仅能由 `snapshot` 建立基准，未直接抓帧。
- **普通模型 · PASS**：重启并重新授权后只读对照原末节点，仅新增一问一答；回复首尾标记各一次、编号 1–12 完整，`COMPLETED`、提交 `2/2`、无工具调用。
- **收尾**：本轮无新增 trace，以上依据用户观察和重启后回读。目标 `idle`、无待审、队列空且未暂停；未重发、未启动 CLI。
- **E2E-ACP-001 · BLOCKED**：按维护者要求暂缓。正式接入后核对安装版本，使用关闭宿主访问的独立 LOCAL Rootfs 和已登录的 `/usr/local/bin/rikka-acp`，不使用 SSH。
- **下一步**：用户在隔离测试对话操作允许、拒绝、Stop、编辑后续聊；只读核对工具 ID、零本地误执行、真实终态、迟到帧隔离与历史保留。验完并核实队列清理后再关闭节点 4。
