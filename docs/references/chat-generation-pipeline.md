# 消息生成链路：从哪里开始读

这是主线代码索引，不是施工顺序。App 路径相对于 `app/src/main/java/me/rerere/rikkahub/`。施工范围看[内核总纲](../core-decoupling-design.md)和[Provider 路线](../provider-continuation-design.md)。

| 要追的问题 | 起点 |
| --- | --- |
| 输入、排队、继续、重新生成 | `service/ConversationFacade` 的 `submit` / `perform` → `ChatService` → `ConversationTurnCoordinator` |
| 下一轮选择从哪里来 | 新建看 `data/model/Project.kt`、`ConversationBindings`；修改看 `service/ConversationMetadataController.configure` → `ConversationChoices.kt` 的 `choose`；持久化值见 `:core:model` 的 `ConversationConfig` |
| 本轮实际发往哪里 | `data/ai/ChatRequestFactory.createContext` → `LocalExecutionTarget.kt`；`LocalTurnScope.requestCurrent` 复核原目标。再看 `createAgent` → `ChatTurnContext.agentRequest` → `:ai:engine` 的 `AgentLoop` → `:ai` 的具体协议和最终请求 |
| 提示词、搜索与工具 | `service/ConversationOptions`、`data/ai/tools/ChatToolFactory`、`data/ai/PromptCompiler`；还要看协议最终声明的内置工具 |
| 模型步骤和工具循环 | `service/LocalModelBackendAdapter` 驱动 `:ai:engine` 的 `runAgent`；每次实际请求前做[上下文维护](../context-management.md) |
| 重开后的审批如何生效 | `recoverInterruptedTurn`、`TurnEngine.resolveToolApproval`；对照 `routeKey` → `LocalTurnScope.toolBinding` → `UIMessagePart.Tool.executionScope` 和 `ApprovalGate.planLocal`，区分决定已保存与工具实际派发 |
| 换模与显式接手 | `service/ReplyContinuation.kt` → `ConversationSession.startBreakpointJob` → `TurnEngine.runTurn` → `:ai:engine` 的 `Breakpoint.kt`。见下方边界 |
| 按目标回放与计量 | `ContextHistory` → `ContextProjection` → `PromptCompiler` → `StepRequest.measure`；协议兼容在 `ProtocolMeasurement.replayTarget`、`ReplayProjection` 和 `ReplayEvidence`，校准见 `InputObservation` |
| 外部 Agent | `service/acp/AcpTurnHost` 管理连接与绑定，`AcpBackend` 处理协议事件。远端工具显示不等于本地派发 |
| 流式内容、审批与落盘 | `service/TurnEngine` 归约 `TurnEvent`；`ConversationSession` 分开维护已提交状态与流式预览。副作用前的 `StepCheckpointed` 不能用预览或异步保存代替 |
| 页面和 Web 看到了什么 | `observeDisplay`、`observeStream`，以及 `web/routes/ConversationStreamRoute.kt`；需要定位现场时见[跨对话调试](../conversation-debugging.md) |
| 生成结束后的工作 | `service/PostTurnCoordinator`；单次请求用量另看 `data/ai/UsageRecorder` |

核对选路别只看聊天入口。从 `getProviderByType`、`generateText` / `streamText` 反查 `TranslationHandler`、`ConversationMetaGenerator`、`ImageOcr`、`MemoryConsolidator`、委派和摘要。`findProvider` 可用于查归属，不证明目标可执行；设置页 `ProviderConnectionTester` 用的是编辑草稿，不代表会话实际选路。

## 换模后继续同一条回复

- **选择不是执行。** `ConversationAction.Configure` 只更新下轮偏好。实际换模应用目标模型的联网默认，重选不重置；明确同时选择搜索则以后者为准。工具暴露取 `ConversationOptions.exposed`，显式撤权看 `LocalTurnScope.searchCurrent`。选模不结束阶段、构造摘要或重发请求。
- **继续不是重新生成。** 只允许当前已提交分支的有效执行现场，排除后要先纳入。原目标等待审批时只处理原卡；换至其他有效目标后，点「继续」才接手。`ExecutionSource.sameTarget` 包含实际渠道、协议与连接域，不能用名称或模型 UUID 授权。老调用仍需核对能力绑定。`prepareForResume` 在工具规划前关闭旧调用，未知结果仍未知。审批用 `approvalId` 而非可复用的协议调用 ID。重新生成助手回复另建候选。
- **审批绑定回复，不是整条分支。** `Conversation.replyNode` 通常指向尾部助手回复。重新生成较早节点时，`commitExecution` 随原件记下尚未结束的 `regeneratingReplyId`，重开可定位，结束或切换分支后不再借用。`ReplyClaim` 在审批落盘及启动时复核节点、候选和输入；发包、历史读取与工具接手均截止于该节点。编辑出来的候选不继承待执行授权。
- **Web 显示不等于原件。** `restoreWebParts` 用原部件位置及公开内容匹配附件，省略状态由服务端原件决定，文字编辑不能恢复附件。`replyMessageId` 标出操作所属回复，`reply_action` 只刷新同代同版本的操作提示，不更新历史或授权。
- **来源跟随部件。** `AgentLoop.segmentsThrough`、`ExecutionSegment` 和 `ResumePoint` 随回复持久化。`data/model/ReplyPresentation.replyMarks` 把原坐标转换为显示边界，供 `TimelineProjection`、复制导出、Web、诊断复用；`previewSource` 只是流式提示。工具结果语义看 `executionState`，有输出不等于已成功。Web 只交付 `publicPart`、可读标签及操作提示，不能把显示副本当历史原件或授权。
- **不要从气泡回填账单。** `usage` 是已提交步骤累计，`lastUsage` 及 `lastRequestSource` 是最后请求（空响应可有账单而无来源段），不拆算旧段。`ConversationUsage` 另估下一次输入；模型规划窗口用于维护，会话严格输入上限用于发包检查。重试和未提交尝试以上报给 `UsageRecorder` 的请求为准，切模、预览和重开不记账。

综合回归：`TurnEngineTest` 中 `selected channel drives send …`，真实渠道分发至离线 HTTP 拦截器，模拟写入、未知结果、审批和重开。核对行为可从 `TurnEngineTest`、`ConversationCheckpointPersistenceTest`、`AcpBackendTest` 与 `ConversationStreamTest` 入手。自动化回放不代表已验证真实外部 CLI。
