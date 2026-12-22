# Phase 02 · 双速会话、`TurnEngine` 与 `ChatService` 彻底拆解

[返回总纲](../architecture-refactoring-plan.md) · 前置：[01 安全与清场](phase-01-safety-persistence.md) · 下游：[03 工具与工作区](phase-03-tool-workspace-runtime.md)

**当前批次：节点 2 候选构建与真机调试验收。** 02A～02D 代码及本地门禁已全部完成；真机验收前不切换阶段。本阶段一次性完成对 `ChatService.kt` 的手术：**分离 `committed/preview` 双速状态、用 `TurnEngine` 包住既有 `AgentLoop`、建立 `ConversationFacade` 门面，并将跨会话诊断协调与生成后辅助任务物理拆出**，绝不留到后续阶段二进宫。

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
  - [x] `ChatService.kt` 物理行数 `<= 900` 行（若直接由 `ConversationFacade` 等替代则原大文件已消解）；单轮 `TurnEngine`、跨会话 `CrossSessionCoordinator`、生成后辅助调度各自独立成文件。
  - [x] `:app` 未新增 `provider is ProviderSetting.Xxx` 分支或全局 `getKoin()` / `KoinComponent` 隐式依赖。
- **定量单测断言与本地集成门禁**（均使用可控挂起点，禁止靠 `delay/sleep` 拼时序）：
  - [x] **双速零写放大断言**：模拟单轮连续推送 20 个流式 chunk，中途穿插一次改标题 `flush`，断言 chunk 期间 `MessageNodeDAO` 写入计数 `== 0`，且改标题落盘未携带未提交的 `preview` 内容。
  - [x] **副作用写前屏障断言**：副作用工具执行前必先同步提交 `outcomeUnknown = true`；注入该次写库失败时，工具实现函数调用计数 `== 0`；写前屏障成功后模拟中断重开，工具不会自动重放。
  - [x] **Stop 保正文防半截调用断言**：在首个 checkpoint 前及工具参数流中途触发取消，断言已展示正文被安全持久化保存，半截工具参数不会变成可执行调用，且 `committedPartCount` 边界准确。
  - [x] **审批单次续跑断言**：待审批消息落盘可恢复；批准/拒绝仅作用于对应分支与仍 pending 的调用，决策持久化后仅启动 `1` 次续跑循环，旧收集器不叠加。
  - [x] **跨会话协调与手动报文导出回归**：`ChatDiagnosticsTest`、`DebugActionsTest`、`DebugSendRequestTest` 全部通过，`CONSUMED` 写前屏障与拒绝 Web `/tool-approval` 越权保持有效；`Compress` 动作产出阶段进度与 trace 事件；`dump_request` 在活跃连续租约下依然 `100%` 强制要求本机手动单次批准且导出内容不含真实 API Key/Token；`./tools/fast-check.sh ai` 与 `./tools/fast-check.sh pre-push --with-web` 全绿。
- **节点 2 真机调试验收**（按 [验收手册](acceptance.md) 执行）：
  - [ ] 打包 `[apk]` 安装后，通过自动调试会话跑通 [E2E-AUTH-001](acceptance.md#e2e-auth-001)（自证 `CrossSessionCoordinator`）、[E2E-RUN-001](acceptance.md#e2e-run-001) 与 [E2E-RUN-002](acceptance.md#e2e-run-002)，并在真机与浏览器各做一次流式显示与工具审批烟雾确认。

### 最新交接

- **当前状态**：02A（`f03ef7b4`）、02B（`605a9f7a`）、02C（`813ed6ad`）与 02D 代码及本地门禁全部收口；本批次以 `[apk]` 触发节点 2 Release 候选包，真机验收通过前不切换总纲阶段。
- **物理拆解 PASS**：`ChatService.kt` 由 2,426 行压至 **742 行**（`<= 900`）；`TurnEngine`（332 行）+ `LocalModelBackendAdapter`（58 行，零写库句柄）、`CrossSessionCoordinator`（609 行）、`PostTurnCoordinator`（250 行）、`ConversationTurnCoordinator`（590 行）、`DatabaseConversationStore`（355 行）、`ConversationMetadataController`（232 行）及 `ConversationFacade`（108 行）各自独立成文件。
- **门面与静态红线 PASS**：Android 各页面 VM、悬浮窗、前台服务及 Web 路由/SSE 统一经 `ConversationFacade` 接入（`ChatVM` 仅因 `mcpManager` 与内部调试审批保留 `ChatService` 注入）；`:app` 零新增 `ProviderSetting` 分支与 `getKoin()`/`KoinComponent` 隐式依赖。
- **02C 回归 PASS**：`CrossSessionCoordinatorTest`、`ChatDiagnosticsTest`、`DebugActionsTest`、`DebugSendRequestTest` 全过；`Compress` 接入阶段进度与 `ContextTrace`，`dump_request` 强制 `leaseId = null` 本机手动单次审批且脱敏密钥、折叠 Base64。
- **02D 回归 PASS**：新增 `PostTurnCoordinatorTest` 并纳入 `tools/app-core-tests.txt`，验证流式预览期间按列写标题/建议零节点落库、会话代次屏障、翻译流单次落盘及异常清空；`./tools/fast-check.sh ai` 与无筛选 `./tools/fast-check.sh pre-push --with-web` 全绿。
- **下一步（节点 2 验收）**：核对候选提交 SHA 与 GitHub Actions Release Run 构建成功后安装候选 APK，在获准的独立测试会话按 [验收手册](acceptance.md) 跑通 `E2E-AUTH-001`、`E2E-RUN-001`、`E2E-RUN-002` 并完成真机/Web 流式与审批烟雾确认，通过后再关闭节点 2 切入 Phase 03。
