# Phase 02 · 双速会话、`TurnEngine` 与 `ChatService` 彻底拆解

[返回总纲](../architecture-refactoring-plan.md) · 前置：[01 安全与清场](phase-01-safety-persistence.md) · 下游：[03 工具与工作区](phase-03-tool-workspace-runtime.md)

**当前批次：02B · TurnEngine 归约与本地适配器。** 本阶段一次性完成对 `ChatService.kt`（现约 2,400 行）的手术：**分离 `committed/preview` 双速状态、用 `TurnEngine` 包住既有 `AgentLoop`、建立 `ConversationFacade` 门面，并将跨会话诊断协调与生成后辅助任务物理拆出**，绝不留到后续阶段二进宫。

## 1. 物理拆分边界与源码入口

追踪 `app/src/main/java/me/rerere/rikkahub/service/`（`ConversationSession.kt`、`ConversationSessionManager.kt`、`ConversationAction.kt`、`ConversationInbox.kt`、`ChatService.kt`、`ChatDiagnostics.kt`、`SessionContext.kt`）、`data/ai/{ChatRequestFactory,UsageRecorder}.kt`、`:ai` 的 `agent/{Agent,AgentLoop}.kt` 以及 `ChatVM`、语音、悬浮窗、前台服务和 `web/routes/` 调用方。

**目标职责切分（严禁在 2,400 行 `ChatService.kt` 外再套一层空壳委托）**：
1. **`ConversationSession`**：产品层唯一内存权威，分离只读流 `committed: StateFlow<Conversation>`（已确认状态）与 `preview: StateFlow<TurnPreview?>`（可丢弃的流式单消息覆盖层，不构第二棵会话树）。
2. **`TurnEngine` + `LocalModelBackendAdapter`**：每轮单一执行宿主，接收结构化 `TurnEvent` 顺序归约至 `ConversationSession`；`LocalModelBackendAdapter` 仅驱动既有 `runAgent`，不持有 DAO / Repository 写句柄。
3. **`CrossSessionCoordinator`**：从 `ChatService` 物理迁出跨会话诊断授权、提案、连续内存租约（15/30/60 分钟、30 次、6 次/分）与目标动作派发。**原样保留既有 `Answered(CONSUMED)` 同步写前落盘屏障与仅限本机批准约束，不新增任何崩溃恢复日志**；同时补齐两项诊断可观测性能力：
   - **手动压缩阶段追踪**：将手动/调试 `Compress` 任务接入 `diagnostics.progress` 阶段推进（规划 → 调模型摘要 → 落盘完成/失败）与 `ContextTrace` 时间线事件。
   - **强制手动单次审批的真实请求导出（`dump_request`）**：仅对已加入 `debug_sessions` 跟踪的目标会话，在内存环形暂存最近一步的投影 `StepRequest` 与 `AIRequestInterceptor` 捕获的真实出站 HTTP JSON（硬性剥离 `Authorization / x-api-key / ?key=` 等密钥并将大体积 Base64 折叠为长度+SHA256 占位）；在 `debug_action` 新增 `dump_request`，**强制 `leaseId = null` 且隐藏连续授权选项（即使存在活跃连续租约也必须本机手动单次点击批准）**，批准后将完整 JSON 投递至观察者绑定的普通工作区 `/workspace/.debug/`（未绑工作区时支持分页回读）。
4. **生成后辅助协调器（如 `PostTurnCoordinator`）**：从 `ChatService` 物理迁出自动标题、聊天建议、记忆整理触发等生成完成后辅助任务。
5. **`ConversationFacade`（及瘦身后的会话编排层）**：统一收拢 Android、语音、Web 与协调器的会话订阅和动作入口（`initialize`、`submit`、`perform`、`observeCommitted/observePreview`）；**拆分完成后 `ChatService.kt`（若保留作内部编排或门面实现）物理代码行数必须 `<= 900` 行**。

## 2. 核心正向数据流契约（MUST）

- **02A 双速隔离契约**：
  - 流式文本、思考 chunk、工具参数拼接与计时只更新 `preview`（绑定 `conversationId`、`incarnation`、`turnId`、目标节点/消息 ID 与基准版本），期间 `committed` 引用不变、数据库节点写入为零。
  - 改标题、置顶、收藏、策略更新与空闲回收 `flush` 只读写 `committed`，绝不把 `preview` 合成视图反写进持久树（UI/Web 过渡期可在展示边缘合成只读视图，但严禁传给持久化、上下文、搜索或工具；SSE 断开必须释放会话引用）。
  - 保持既有锁序（`initializationMutex` → `writeMutex` → 会话轻量状态更新），挂起操作期间不持 monitor 锁、不跨网络持 `writeMutex`。
- **02B `TurnEngine` 归约与保真契约**：
  - `AgentEvent.MessageUpdated` 流式预览归约为 `PreviewUpdated`；`AgentHooks.onCheckpoint(message)` 归约为同步屏障 `StepCheckpointed`（携带精确 `UIMessage`，调用 01 的增量写确认落盘并校验代次/目标后才返回及触发 `SessionContext.onDurableStep`，严禁异步队列抢先返回）。
  - 精确区分并保留终态：`AwaitingApproval`（持久化含 pending 决策消息并阻塞队列）、`Completed`（仅真实完成才触发标题/建议/记忆整理）、`StepLimitReached`、`Truncated`、`Paused`、`Cancelled`（继续向上传播协程取消）与 `Failed`。
  - 完整保留 `Reasoning` 签名/`encrypted_content`/`origin`、`ServerTool`、`UIMessageAnnotation`、图片、`Notice`、工具批次与 `UsageRecorder.wrap` 独立计量（不拆成字符串重拼，不重复入账）。

## 3. 刚性验收门禁

- **结构与物理瘦身硬指标**：
  - [ ] `ChatService.kt` 物理行数 `<= 900` 行（若直接由 `ConversationFacade` 等替代则原大文件已消解）；单轮 `TurnEngine`、跨会话 `CrossSessionCoordinator`、生成后辅助调度各自独立成文件。
  - [ ] `:app` 未新增 `provider is ProviderSetting.Xxx` 分支或全局 `getKoin()` / `KoinComponent` 隐式依赖。
- **定量单测断言与本地集成门禁**（均使用可控挂起点，禁止靠 `delay/sleep` 拼时序）：
  - [x] **双速零写放大断言**：模拟单轮连续推送 20 个流式 chunk，中途穿插一次改标题 `flush`，断言 chunk 期间 `MessageNodeDAO` 写入计数 `== 0`，且改标题落盘未携带未提交的 `preview` 内容。
  - [x] **副作用写前屏障断言**：副作用工具执行前必先同步提交 `outcomeUnknown = true`；注入该次写库失败时，工具实现函数调用计数 `== 0`；写前屏障成功后模拟中断重开，工具不会自动重放。
  - [x] **Stop 保正文防半截调用断言**：在首个 checkpoint 前及工具参数流中途触发取消，断言已展示正文被安全持久化保存，半截工具参数不会变成可执行调用，且 `committedPartCount` 边界准确。
  - [x] **审批单次续跑断言**：待审批消息落盘可恢复；批准/拒绝仅作用于对应分支与仍 pending 的调用，决策持久化后仅启动 `1` 次续跑循环，旧收集器不叠加。
  - [ ] **跨会话协调与手动报文导出回归**：`ChatDiagnosticsTest`、`DebugActionsTest`、`DebugSendRequestTest` 全部通过，`CONSUMED` 写前屏障与拒绝 Web `/tool-approval` 越权保持有效；`Compress` 动作产出阶段进度与 trace 事件；`dump_request` 在活跃连续租约下依然 `100%` 强制要求本机手动单次批准且导出内容不含真实 API Key/Token；`./tools/fast-check.sh ai` 与 `./tools/fast-check.sh pre-push --with-web` 全绿。
- **节点 2 真机调试验收**（按 [验收手册](acceptance.md) 执行）：
  - [ ] 打包 `[apk]` 安装后，通过自动调试会话跑通 [E2E-AUTH-001](acceptance.md#e2e-auth-001)（自证 `CrossSessionCoordinator`）、[E2E-RUN-001](acceptance.md#e2e-run-001) 与 [E2E-RUN-002](acceptance.md#e2e-run-002)，并在真机与浏览器各做一次流式显示与工具审批烟雾确认。

### 最新交接

- **当前状态**：节点 1 已通过；02A 已落地，仍在 Phase 02，未到节点 2。`ChatService.kt` 现 2,426 行，≤900 行与三项协调/执行拆分仍待完成。
- **边界**：`ConversationSession.committed` 是唯一业务树，`preview` 仅存一条 `TurnPreview`。聊天列表、悬浮窗和 Web SSE 走 `observeDisplay`；上下文、搜索、收藏、工具与普通落盘只读已确认状态。Web 仍使用现有事件协议。
- **回归**：`service.ConversationPreviewTest` 纳入默认门禁。20 个分片中途改标题 `flush`：DAO 写 0，精确检查点插入 1 次；Stop 保留正文且不提升半截调用。`ai` 与 `pre-push --with-web` 通过，未做真机验收。
- **下一步 02B**：从 `ChatService.runTurn` 提取 `TurnEngine` / `LocalModelBackendAdapter`，复用 `beginReply → showPreview → checkpoint / commitReply → finishGeneration`，保留单收集器、同步写前屏障和 `SessionContext.onDurableStep`。以真实 `runAgent` 补齐副作用失败零执行、重开不重放、审批单次续跑与各终态回归。
- **随后**：本阶段内继续拆出跨会话诊断（含手动压缩追踪及单次审批导出）、生成后协调器并收拢门面，完成全部门禁后再做节点 2。
