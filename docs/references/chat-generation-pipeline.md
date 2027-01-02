# 消息生成链路：从哪里开始读

这是主线代码索引，不是施工顺序。`service/` 和 `data/ai/` 的会话业务在 `core/runtime/src/main/kotlin/me/rerere/rikkahub/`，Android 适配在 `app/src/main/java/me/rerere/rikkahub/`。同包不是共享源码，跨模块按符号定位。查行为见[执行、工具与恢复](../mechanisms/execution.md)和[模型、渠道与跨模型接手](../mechanisms/provider.md)，查模块分工见[编译依赖](../architecture.md#3-逻辑协作与编译依赖)，查验证入口见[分层复验](#如何分层复验)。

| 要追的问题 | 起点 |
| --- | --- |
| 宿主能决定什么 | `AppModule` → `AndroidChat.androidChatService` 将设置、存储和设备能力交给 Runtime 的 `ChatService`。同一实例提供 `ChatControls`、`ConversationFacade`；App 的 `AndroidGenerationHost` 只管保活、消息效果与文案。`ChatGenerationForegroundService.onTimeout` → `stopExecution` 校验原执行 |
| 输入、排队、继续、重新生成 | `service/ConversationFacade` 的 `submit` / `perform` → `ChatService` → `ConversationTurnCoordinator` |
| 下一轮选择从哪里来 | 新建看 `ConversationPreset.newConversation`、App 的 `SettingsCatalog` / `ConversationBindings`；修改看 `service/ConversationMetadataController.configure` → `ConversationChoices.kt` 的 `choose`；持久化值见 `:core:model` 的 `ConversationConfig` |
| 本轮实际发往哪里 | `ConversationTurnCoordinator.prepareClientTurn` → `ConversationCatalog.kt` 的 `chatInputs` / `resolve` → `:core:runtime` 的 `targetOn`、`LocalExecutionTarget` 与 `LocalTurnBinding`。`ChatRequestFactory.createContext` 装配请求，`LocalTurnScope.requestCurrent` 按原选择复核 `requestKey` 与授权。再看 `createAgent` → `ChatTurnContext.agentRequest` → `:ai:engine` 的 `AgentLoop` → `:ai` 的具体协议 |
| 普通输入何时写进历史 | `ConversationInbox.takeNext` → `ChatService.dispatchInbox` → `ConversationTurnCoordinator.sendQueuedMessage`。本地看 `ConversationSession.commitQueuedMessage`（定义在 `ConversationTurnCoordinator.kt`），原生看 `AcpTurnHost.send`。取走队首、写入输入和模型收到请求是三个时点。 |
| 失败来自哪里，能否缩减输入重试 | `TextTransport.kt` → `ErrorParser.kt` 的 `Throwable.isInputRejection` → `AgentLoop.generateStep` → `SessionContext.prepare`；对照 `TurnOutcome` 与 `ChatError`，错误卡的来源标签不能决定重试。 |
| 首发偏好何时记录 | `ConversationTurnCoordinator.sendQueuedMessage` → `commitQueuedMessage` → `runTurn` 绑定后 `rememberFirstSend`；不从回复或后续选择反推 |
| 空闲维护和单条摘要 | `SessionContext.kt` 中 `manualPlan` → `MaintenancePreview.requireApproval`；`compressionContext` → `dispatchCompression`，同 `HandoffBudget` 使用 `prepareCompressionStep` |
| 保存的协议和实际报文不同 | `ProviderConfigure` → 各 API Key 类型的 `effectiveClientCompat` → `requestProtocol()` / `ProviderCapabilities`。核对[客户端标识与参数合并](../../ai/README.md#客户端兼容模式)，追到最终 URL、系统提示和正文 |
| 选了搜索却没有工具 | `ConversationChoices.choose` 换模时用 `withSearchDefault` 更新默认；`ConversationConfig.chatTools` → Runtime `resolveTools` → `ChatRequestFactory.createContext` → `SessionCollaboration.executors` → `ToolResolution.checkExecutors`。外部搜索看 `ChatToolFactory`，Google 组合看 `GoogleCompatibility` 与 `toolFields`。 |
| [仅搜索与分离请求](../mechanisms/provider.md#google-搜索与函数工具如何配合) | `ChatSendController.decide` 或 `ConversationRoutes.sendAction` → `Send.searchOnly` → `QueuedInput` → `HistoryInput` → `turnAccess`。分离查 `modelSearchTool`、`LocalTurnScope.searchCurrent`、`GenerationBinding` 与 `UsageSource.MODEL_SEARCH`。 |
| 预览与运行不一致 | `SearchPicker`、`PresetPreview.Impact`、`RunningExecution.search` → `PublicOptions` 的 `nextSearch` / `runningSearch`。核对 `streamHints` → `options_changed` → Web `useConversationOptions`，不在前端重算策略。 |
| 升级与备份恢复 | `RikkaHubApp` → `upgradeHistory` / `BackupManager.stageRestore` → `validateHistoryCopy` → `AppDatabaseFactory.staged` → `Migration_41_42` → `PendingRestore`。用 `FrozenHistoryTest`、`HistoryUpgradeTest` 对照原库和备份。 |
| 已有会话间的单层委派 | `ConversationTurnCoordinator.runTurn` → `Conversation.turnAccess` → `SessionCollaboration.executors`。沿 `ConversationSession.controlledCall` 查 A 的已提交派发，沿 `SessionCollaboration.deliver` → `ConversationSession.acceptInput` 查 B 的接收。 |
| 委派回报与撤权 | `TurnEngine` → `SessionCollaboration.settled`，按 `CollaborationHistory` 核对已保存终态，`CollaborationShell` 关联实际后台调用。`SessionCollaboration.dispatch/receive` 与 `ChatService.dispatchInbox` 共用执行槽；`historyChanged` 核对接管、分支失效和停止。`SessionCollaborationTest` 对照发包、审批、写失败、乱序回报和撤权。 |
| 原件执行与补充 | [H02](../message-history-design.md#h02-让执行与恢复直接使用响应和调用事实)：`ConversationSession.reserveOriginal` → Runtime 的 `startOriginalTurn`、`selectStep` → Engine 的 `OriginalStep`、`AgentLoop.executeOriginals`。补充走 `commitSupplement`，不走 `takeNext`；按 `OriginalTurnTest` 对照重试、候选、审批、停止与重开。 |
| 模型步骤和工具循环 | `service/LocalModelBackendAdapter` 驱动 `:ai:engine` 的 `runAgent`；`AgentHooks.prepareStep` 在模型步骤前做[上下文维护](../mechanisms/context.md) |
| 原件消费者 | [H04](../message-history-design.md#h04-从实际消费者撤下聚合回复的写入职责)：`originalRows` → `HistoryDisplay` / `TranscriptScope` → 时间线、Web、诊断；`SupplementPanel` 的操作经 `ChatVM` 提交到原执行，未发不转普通队列。设备验证用 `tools/e2e.sh originals`。 |
| 原件上下文与证据 | [H03](../message-history-design.md#h03-从同一批原件生成模型输入和可回读证据)：`contextMaterials` → `ContextHistory.modelBranch` → 请求投影或 `ConversationHistoryReader`；`StageEvidence`、`WorkSources`、`blockVersion` 校验原件范围。`ContextProjection.forStep` 只追加本步新选中的补充。 |
| 哪些历史进了请求 | `ContextHistory` → `ContextProjection` → `PromptCompiler`。从 `ProtocolMeasurement.kt` 的 `requestHistory` 与 `replayTarget` 追到 `ReplayProjection`、`ReplayEvidence`，按原部件核对来源和整批配对 |
| 计量是否和出站一致 | `PromptCompiler.preparation` → Runtime 的 `StepRequest.measure` / `RequestMeter` → Engine 的 `measurementPayload` / `countedHistory`。`AppRequestMeter` 装配协议回放和文件版本；对照 `generationOverrides` 和实际编码。独立摘要看 `HandoffBudget.fit` 与 `dispatchCompression`，空闲预览看 `manualPlan`。文件上传回退看 `GoogleFileManager`；连续与重开校准看 `InputObservation.kt`、`RestoreUsage.kt`，派发看 `SessionContext.validateBudget` |
| 流式内容、审批与落盘 | `service/TurnEngine` 归约 `TurnEvent`；`ConversationSession` 分开维护已提交状态与流式预览。副作用前的 `StepCheckpointed` 不能用预览或异步保存代替 |
| 页面和 Web 看到了什么 | `observeDisplay`、`observeStream`、`web/routes/ConversationStreamRoute.kt`。`replyMessageId` 标出操作对象，同代同版本的 `reply_action` 只刷新操作提示，`options_changed` 只让浏览器重查有效选项。附件编辑看 `restoreWebParts`；现场检查见[跨对话调试](../conversation-debugging.md) |
| 外部 Agent | Runtime 的 `AcpTurnHost` 先失效旧绑定，通过 App `AndroidAcp` 提供的目标交给 `:acp` 的 `workspaceTarget`、`AcpBackend` 处理连接和协议事件。终态提交后才能重绑。远端工具显示不等于本地派发 |
| 生成结束后的工作 | `PostTurnCoordinator` 决定时序。标题与建议经 `MetadataSource` → App `ServicePostTurnHost` / `ConversationMetaGenerator` → `GenerationBinding` 复核派发；`ConversationSession.updateMetadata` 持锁复核同一份来源。见[会话与宿主的边界](../mechanisms/execution.md#会话与宿主的边界)。按请求记账另看 `data/ai/UsageRecorder` |

核对选路别只看聊天入口。从 `getProviderByType`、`generateText` / `streamText` 反查 `TranslationHandler`、`ConversationMetaGenerator`、`ImageOcr`、`MemoryConsolidator`、委派和摘要。`findProvider` 可用于查归属，不证明目标可执行；设置页 `ProviderConnectionTester` 用的是编辑草稿，不代表会话实际选路。

## 如何分层复验

- **内核**：用 `./tools/fast-check.sh :core:runtime:test --rerun`，核对 `:core:runtime:test` 实际执行、XML 无漏项、任务中没有 `:app:`。`RuntimeServiceTest` 从正式会话操作、预览、审批、队列和委派入口驱动，替换网络、存储和系统效果，不替换调度、选材和提交决定。
- **跨轮对照**：让 A 并行读取时收到补充，另排一条消息并改选 B。核对 A 重试不改投，补充只记一次；中断重开队列暂停，显式由 B 接手不沿用旧授权，手动恢复队列不重放。对照旧批次的自动引用与用户固定内容，检查 B 实际收到什么、原文能否按版本回读，不只看气泡。
- **App 集成**：`CollaborationServiceTest` 对照真实装配、SQLite 和 HTTP 拦截，`SessionCollaborationTest` 用 `prepareClientTurn` 复验精确故障点。委派报告经整理、换模、重开和分叉仍是证据，不变成用户指令或新授权。`OriginalHistoryTest` 核对分叉和重开后的原件版本。
- **协议与设备**：协议编码看 `ProtocolReplayBudgetTest`，设备专项见[验收选择](../../tools/FAST_CHECK.md#业务验收选择)。`LegacyRows` 只对照旧行及 C01 冻结载荷，不能用它证明现行开轮和审批。

## 换模后继续同一条回复

1. **定位回复。** `ConversationEdits.kt` 的 `replyNode` 通常指向尾部助手回复。较早节点重新生成时，`startOriginalTurn` 随原件保存未结束的 `regeneratingReplyId`。对照 `replyTargetOf` 和 `LocalTurnScope.currentHistory`，发包、回读和审批续行都不能借用后续节点。
2. **区分两条入口。** 显式继续看 `ReplyContinuation.kt` 的 `continuation` → `ConversationTurnCoordinator.continueFromBreakpoint` → `ConversationSession.startBreakpointJob`。审批看 `recoverInterruptedTurn`、`approvalTarget` → `TurnEngine.resolveToolApproval` → `ReplyClaim.current`。匹配 `approvalId` 而非可复用的协议调用编号；复核提交版本、选中候选、输入与排除。操作提示不授权。
3. **在工具规划前确认归属。** `TurnEngine.runTurn` → `reserveOriginal` → `startOriginalTurn`。显式接手可关闭旧调用；普通审批或自动续行须通过 `requireOwnership`。`AgentLoop` 可能先 `planTools` 再请求模型，只改出站历史无法阻止重派。旧记录还要核对 `LocalTurnScope.toolBinding` → `UIMessagePart.Tool.executionScope`、委派绑定及 `ApprovalGate.planLocal`。
4. **核对追加位置。** `ModelStep`、`ModelResponse` 和补充输入决定 `originalRows` 里的来源与问题组。展示段由这些原件生成，`previewSource` 只供展示。`ReplyPresentation.kt` 的 `replyMarks` / `visibleMarks` 供时间线、复制导出、Web 和诊断复用；工具事实看 `executionState`，Web 公开字段看 `publicPart`。
5. **分开核算。** `reportedUsage` 汇总已采纳响应的 `usage`，`lastUsage` 与 `lastRequestSource` 描述最后请求。`ConversationUsage` 另估下一次输入。未提交尝试以上报给 `UsageRecorder` 的请求为准，不从显示段拆算账单。

## 改协议时先判断影响范围

- **只变报文格式**：从对应协议的编码器或流解码器改起，保留能稳定表达原意的历史格式。一般字段改名不应要求迁移会话、改其他厂商或让用户填写版本。若新限制改变了实际选路、工具组合或可用能力，就要回到目标解析，不能只在最后发包时删字段。
- **改变历史回放**：从响应解码追到下一次真实请求。先查[来源和批次边界](../mechanisms/provider-rationale.md#为什么一次切换要管到后面的每次请求)，再比对 `ReplayTarget.project`、计量和编码。共用的是「发不发、发几次、在哪个批次」，不是让编码器发送计量副本。给特殊规则就近留下协议依据或能区分行为的样本，不用每次重查所有供应商。
- **验证差异**：固定其他内容，只放大一份材料。若目标只收到等长的省略提示，请求体预算不应随原附件增大；若签名随报文增长，传输预算也应增长，但不应按正文增加 token。比较增量，不要求估算的封装字节与最终 JSON 逐字相等。再看裁剪是否只计算实际能省下的部分。
- **涉及可见性或编辑**：沿实际入口走到下一次发包。Web 只改文字时，公开副本里缺少内部字段不代表用户恢复了原附件。比较编辑前后同一转发目标收到的是占位还是原文；仅检查旧候选仍存有省略标记，发现不了新候选误发。

## 按故障选离线样本

| 想复核什么 | 从哪里看、对照什么 |
| --- | --- |
| 选路与兼容 | `LocalExecutionTargetTest`、`GenerationDispatchTest`、`ConversationConfigTest`：对照已保存选择、真实分发和出站工具声明，不在测试里先指定预期编码器。 |
| Google 输入与恢复 | `SettingsStoreTest` 对照旧设置、模型覆盖、备份暂存应用与重开；`ChatSendControllerTest`、`ConversationStreamTest`、`WebSettingsTest` 检查仅搜索、同版本刷新和诊断白名单。`ConversationCheckpointPersistenceTest` 验排队事务与重开。 |
| Google 搜索与函数 | `ToolResolutionTest`、`GoogleToolCombinationTest` 对照无函数、两种传输、第二包与签名。`CollaborationServiceTest` 的 G06 九组在普通、Antigravity、DSH 各切三种组合，从 Android 发送决策和 Web 消息映射进入 `ChatService`，检查 HTTP、来源、审批、文件、落库及用量；同类另验无来源、隔离、撤权、停止迟到和重试。替换的是外部模型与工具环境，不代替 UI 操作、设备或真实渠道验收。 |
| 回放与体积 | `ProtocolReplayBudgetTest`、`ReplayContinuityTest`、`GoogleRequestBudgetTest`：同协议不同渠道 A → B → B → A，检查私有材料、证据配对和最终报文的体积变化。 |
| 中断、重开与换目标 | `OriginalTurnTest` 走正式 `TurnEngine.runTurn` 和文件 SQLite，核对手动接手、审批、反序回执和重新生成；`AcpTurnHostTest` 走原生观察。`TurnEngineTest` 中 `selected channel drives send …` 与 `approving regenerated history …` 直接走正式执行器，检查 A → B → 重开 → A 的 HTTP 请求、未知结果不重派及历史候选的输入前缀。审批拒写后再处理同批另一项，见 `CollaborationServiceTest` 的 `failedApprovalSiblingAllowed` / `failedApprovalSiblingDenied`；失败的决定不能被带回。 |
| 计量与恢复基线 | [C01 合成回放](../../app/src/test/resources/context-c01-baseline/README.md)、`RequestMeterTest`、`RequestPreparationTest`、`ClaudeHistoryMeterTest`：分开完整请求、无工具摘要和空闲历史。`GenerationDispatchTest` 验证流式拒绝与状态码。 |
| 存储与观察入口 | `OriginalHistoryTest`、`OriginalTurnTest`、`ConversationStreamTest`、`WebSettingsTest`：核对落盘失败、提示刷新和字段白名单。原生续接另看 `AcpBackendTest`，离线样本不代表已验证真实外部 CLI。 |
