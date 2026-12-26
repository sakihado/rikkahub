# 消息生成链路：从哪里开始读

这是主线代码索引，不是施工顺序。App 路径相对于 `app/src/main/java/me/rerere/rikkahub/`。施工范围看[内核总纲](../core-decoupling-design.md)和[Provider 路线](../provider-continuation-design.md)。

| 要追的问题 | 起点 |
| --- | --- |
| 输入、排队、继续、重新生成 | `service/ConversationFacade` 的 `submit` / `perform` → `ChatService` → `ConversationTurnCoordinator` |
| 下一轮选择从哪里来 | 新建看 `data/model/Project.kt`、`ConversationBindings`；修改看 `service/ConversationMetadataController.configure` → `ConversationChoices.kt` 的 `choose`；持久化值见 `:core:model` 的 `ConversationConfig` |
| 本轮实际发往哪里 | `data/ai/ChatRequestFactory.createContext` → `LocalExecutionTarget.kt`；`LocalTurnScope.requestCurrent` 复核原目标。再看 `createAgent` → `:ai:engine` 的 `AgentLoop` → `:ai` 的具体协议和最终请求 |
| 提示词、搜索与工具 | `service/ConversationOptions`、`data/ai/tools/ChatToolFactory`、`data/ai/PromptCompiler`；还要看协议最终声明的内置工具 |
| 模型步骤和工具循环 | `service/LocalModelBackendAdapter` 驱动 `:ai:engine` 的 `runAgent`；每次实际请求前做[上下文维护](../context-management.md) |
| 重开后的审批如何生效 | `recoverInterruptedTurn`、`TurnEngine.resolveToolApproval`；对照 `routeKey` → `LocalTurnScope.toolBinding` → `UIMessagePart.Tool.executionScope` 和 `ApprovalGate.planLocal`，区分决定已保存与工具实际派发 |
| 外部 Agent | `service/acp/AcpTurnHost` 管理连接与绑定，`AcpBackend` 处理协议事件。远端工具显示不等于本地派发 |
| 流式内容、审批与落盘 | `service/TurnEngine` 归约 `TurnEvent`；`ConversationSession` 分开维护已提交状态与流式预览。副作用前的 `StepCheckpointed` 不能用预览或异步保存代替 |
| 页面和 Web 看到了什么 | `observeDisplay`、`observeStream`，以及 `web/routes/ConversationStreamRoute.kt`；需要定位现场时见[跨对话调试](../conversation-debugging.md) |
| 生成结束后的工作 | `service/PostTurnCoordinator`；单次请求用量另看 `data/ai/UsageRecorder` |

核对选路别只看聊天入口。从 `getProviderByType`、`generateText` / `streamText` 反查 `TranslationHandler`、`ConversationMetaGenerator`、`ImageOcr`、`MemoryConsolidator`、委派和摘要。`findProvider` 可用于查归属，不证明目标可执行；设置页 `ProviderConnectionTester` 用的是编辑草稿，不代表会话实际选路。

核对行为可从 `TurnEngineTest`、`ConversationCheckpointPersistenceTest`、`AcpBackendTest` 与 `ConversationStreamTest` 入手。自动化回放不代表已验证真实外部 CLI。
