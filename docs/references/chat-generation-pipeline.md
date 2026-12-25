# 消息生成链路：从哪里开始读

这是主线代码索引，不是施工顺序。App 路径相对于 `app/src/main/java/me/rerere/rikkahub/`。

| 要追的问题 | 起点 |
| --- | --- |
| 输入、排队、继续、重新生成 | `service/ConversationFacade` 的 `submit` / `perform` → `ChatService` → `ConversationTurnCoordinator` |
| 新会话和设置如何进入请求 | `data/model/Project.kt`、`ConversationConfig.kt`，写入看 `service/ConversationMetadataController` |
| 本地一轮用了哪些模型、提示词和工具 | `data/ai/ChatRequestFactory.createContext`、`context/LocalTurnScope`、`PromptCompiler`、`tools/ChatToolFactory` |
| 模型步骤和工具循环 | `service/LocalModelBackendAdapter` 驱动 `:ai` 的 `runAgent`；每次实际请求前做[上下文维护](../context-management.md) |
| 外部 Agent | `service/acp/AcpTurnHost` 管理连接与绑定，`AcpBackend` 处理协议事件。远端工具显示不等于本地派发 |
| 流式内容、审批与落盘 | `service/TurnEngine` 归约 `TurnEvent`；`ConversationSession` 分开维护已提交状态与流式预览。副作用前的 `StepCheckpointed` 不能用预览或异步保存代替 |
| 页面和 Web 看到了什么 | `observeDisplay`、`observeStream`，以及 `web/routes/ConversationStreamRoute.kt`；需要定位现场时见[跨对话调试](../conversation-debugging.md) |
| 生成结束后的工作 | `service/PostTurnCoordinator`；单次请求用量另看 `data/ai/UsageRecorder` |

核对行为可从 `TurnEngineTest`、`ConversationCheckpointPersistenceTest`、`AcpBackendTest` 与 `ConversationStreamTest` 入手。自动化回放不代表已验证真实外部 CLI。
