# Kotlin 代码导航

在目标工作树运行，不用先读整张表。脚本以自身所在仓库为准，查磁盘上的 `.kt`（含未提交修改），不建索引。需要 Python 3.9+ 和 Git；推荐安装 `rg` 和支持 `outline` 的 `ast-grep`，两者都可选。

```sh
python3 tools/code-nav.py locate '工具之间有空气泡'
python3 tools/code-nav.py symbol ChatMessageBubble
python3 tools/code-nav.py impact TimelineProjection --limit 8
```

- `locate` 用中英文关键词选出下表中最匹配的一行，入口从左往右读。没命中时换短关键词；知道标识符就用 `symbol`。三条命令默认最多列 12 条，`--limit` 可设 1–40。
- `symbol` 查单个 Kotlin 标识符（区分大小写）；`impact` 另列引用候选和相关测试。不是编译器调用图：同名、注释和字符串可能误命中，别名和间接依赖可能漏掉。
- 输出仓库相对路径和当前行号。`ast-grep outline` 可用时给出定义范围，否则只给声明候选行。用 `sed -n '起,止p' 文件` 或 `workspace_read_file` 的 `offset` 和 `limit` 读局部。回归问题可先 `git log -G '符号' -- 文件`。

## 功能路由

这张表也是脚本的数据源。各列用空格分词；入口写 `文件名#符号`（省略 `.kt`，文件与符号同名时只写文件名），测试写文件名。只记录稳定入口，不存行号。测试是排查建议，不代表默认构建一定覆盖。

| 功能 | 关键词 | 入口 | 测试 |
| --- | --- | --- | --- |
| 工具间空气泡 | 空气泡 空白气泡 空泡 小豆子 纯换行 空白文本 工具链断开 whitespace | MessagePartBlock#groupMessageParts TimelineProjection#projectBody TimelineProjection#addMarkdown | ChatMessageCotTest TimelineProjectionTest |
| 助手气泡 | 气泡 助手消息气泡 连续气泡 隔断 黑缝 分段 拆分气泡 圆角 bubble | ChatTimeline#timelineConfig TimelineProjection#addMarkdown ChatMessage#TimelineBlock ChatMessage#bubbleShape ChatMessage#ChatMessageBubble ChatList#timelineItemTopSpacing ConversationExport#exportItemTopSpacing | TimelineProjectionTest TimelineComposeTest |
| 时间线与分块 | 扁平 时间线 分块 投影 渲染卡顿 timeline | ChatTimeline#rememberTimeline TimelineProjection TimelineProjection#projectBody ChatList#ChatListNormal | TimelineProjectionTest TimelineComposeTest |
| 滚动定位 | 置顶 跳转 滚动 锚点 对话地图 多选 scroll anchor | ChatScrollAnchor#ChatScrollAnchorState TimelineIndexMap ChatListOverlays#MessageJumper ChatSelection#ChatSelectionState | TimelineIndexMapTest TimelineComposeTest |
| 思考与工具折叠 | 思考链 再显示 折叠 展开 步骤 reasoning | MessagePartBlock#collapsedVisibleCount ChatMessageCot#ThinkingStepsSummary ChainOfThought#ChainOfThoughtCollapseControl ChatMessageTools#ChatMessageToolStep | ChatMessageCotTest ChatUiInteractionStateTest |
| 问答卡片 | ask_user 待回答 问答草稿 离屏草稿 | ChatMessageTools#AskUserToolStep ChatUiInteractionState AskUserTool#buildAskUserTool | ChatUiInteractionStateTest TimelineComposeTest |
| Markdown 与表格 | markdown 文档缓存 公式 表格 代码块 latex table | Markdown#MarkdownBlock MaterialMarkdown MarkdownDocumentCache DataTable#createDataTableMeasurePolicy | MarkdownDocumentCacheTest MarkdownTableMathRegressionTest DataTableMeasurePolicyTest |
| 长图导出 | 长图 导出图片 导出 export | ConversationExport#writeImageExport ConversationExport#ExportedChatMessage ChatMessage#TimelineBlock ConversationExport#exportItemTopSpacing | TimelineProjectionTest |
| 输入与发送 | 输入框 长按追加 发送消息 发送按钮 编辑消息 composer send | ChatInput ChatComposerField ChatComposerBar#SendButton ChatSendController#decide | ChatSendControllerTest ChatInputStateTest |
| 聊天控制面板 | 控制面板 控制栏 上下文维护 面板设置 controlsheet | ChatControlSheet ChatControlSections#ContextMaintenanceSection ContextPolicyPicker | ContextManagerTest |
| 项目空间 | 空间 项目目录 文件夹 侧栏 预设筛选 project folder | ChatDrawerVM ProjectControls#DirectoryFilters ProjectRepository ConversationRoutes#directoryFilter FolderRoutes#folderRoutes | ConversationProjectTest ProjectRoutesTest |
| 会话记录 | 候选 选择 配置原件 上下文引用 | Conversation#MessageNode ConversationConfig ConversationContext | ConversationRecordTest ConversationUpsertMessageTest |
| 消息记录 | 消息序列化 历史格式 部件版本 | Message#UIMessage UIMessagePart ContextUnit#version | UIMessageSerializationTest ConversationLegacyBaselineTest |
| 会话配置与提示词 | 系统提示词 预设快照 助手配置 项目提示词 prompt | ConversationBindings#getAssistantOf SystemPromptVariables#resolve PromptCompiler#compile | ConversationConfigTest SystemPromptVariablesTest PromptCompilerTest |
| 会话状态 | 会话持久化 已提交 预览态 落盘 committed preview session | ConversationSession#update ConversationSession#observeDisplay ConversationSessionManager | ConversationSessionTest ConversationSessionManagerTest |
| 引擎与协议 | 流合并 请求契约 供应商配置 engine | Provider#TextGenerationParams ProviderSetting StreamChunkHandler ProviderManager | StreamChunkHandlerTest AgentLoopTest ProviderRequestGoldenTest |
| 回放与计量 | 请求测量 签名来源 跨目标历史投影 工具证据 附件估算 传输字节 | ContextProjection#measure ReplayProjection#projectMessage ReplayEvidence#historyEvidence MeasurementPayload HistoryPayload#countedHistory RequestSize#estimateRequestBytes ProtocolMeasurement#replayTarget | ProtocolReplayBudgetTest PromptCompilerTest HistoryMaterialsTest GoogleCompatAndThoughtSignatureTest GoogleRequestBudgetTest |
| 模型选择与搜索 | 模型选择 选模 换模 切换模型 联网默认 内置搜索 外部搜索 执行目标 渠道覆盖 provider | ConversationChoices#choose ConversationOptions#options LocalExecutionTarget#localTarget LocalTurnScope#searchCurrent ChatRequestFactory#agentRequest | ConversationConfigTest LocalExecutionTargetTest LocalTurnScopeTest |
| 断点接手 | 断点 断点继续 换模型接手 待审批 resume | ReplyContinuation#continuation ReplyContinuation#startBreakpointJob TurnEngine#runTurn Breakpoint#prepareForResume Breakpoint#ResumeTarget | TurnEngineTest DebugActionsTest ConversationSessionTest |
| 回复来源 | 执行来源 多来源 来源展示 接续标记 | ExecutionSegment AgentLoop#segmentsThrough ReplyPresentation#replyMarks TimelineProjection#projectBody WebDto#toDto PublicMessagePart#publicPart | TurnEngineTest TimelineProjectionTest ConversationStreamTest |
| 用量归属 | 用量 token 统计 计费 末次请求 规划窗口 | AgentLoop#withStepStats Message#lastRequestUsage ChatMessageNerdLine ConversationUsage#usageSummary InputCapacity UsageRecorder | ConversationUsageTest UsageRecorderTest TurnEngineTest |
| 模型生成与续写 | 模型调用 生成循环 工具执行 继续生成 续写 重试 agentloop retry | ConversationTurnCoordinator#runTurn TurnEngine#runTurn AgentLoop#generateStep AgentLoop#executeTools | AgentLoopTest TurnEngineTest |
| 工具审批 | 审批 批准 拒绝 工具授权 approval | ApprovalGate#planLocal ApprovalGate#acceptsDecision ConversationMessages#approvalTarget TurnEngine#resolveToolApproval | ConversationMessagesTest AgentLoopTest TurnEngineTest |
| 上下文压缩 | 上下文裁剪 压缩 上下文预算 上下文管理 历史裁剪 摘要 context handoff trim | ContextManager#prepare MaintenancePlan#planMaintenance ContextPlanner#trim ContextHistory#display | ContextManagerTest ContextV2Test |
| 工具历史归档 | 工具结果截断 工具输出 归档 历史回读 短引用 conversation_history archive | HistoryArchive#wrap ToolOutputStore ConversationHistoryReader HistoryEvidence HistoryText | ToolOutputStoreTest ConversationHistoryReaderTest |
| 消息翻译 | 译文 翻译 translation | TranslationHandler#translateText PostTurnCoordinator#translateMessage ChatMessageTranslation#CollapsibleTranslationText | PostTurnCoordinatorTest MarkdownDocumentCacheTest |
| 工作区文件 | 工作区 文件读取 文件编辑 执行命令 workspace workspace_read_file workspace_edit_file workspace_shell | WorkspaceTools#createWorkspaceTools WorkspaceTools#createReadFileTool WorkspaceTextPage#workspaceTextPage WorkspaceTools#createEditFileTool WorkspaceTools#createShellTool | WorkspaceFileToolsTest WorkspaceLayoutTest |
| 工作区搜索 | 文件发现 工作区搜索 列文件 workspace_search workspace_list_files | WorkspaceDiscoveryTools#workspaceDiscoveryTools WorkspaceDiscovery#WorkspaceScanner | WorkspaceDiscoveryToolsTest WorkspaceDiscoveryTest |
| 对话调试 | 对话调试 跨会话 调试授权 debug_read debug_action debug | DebugRead#debugReadView DebugActions#parseDebugCommand CrossSessionCoordinator#resolveDebugSend | DebugActionsTest CrossSessionCoordinatorTest |
| Web 会话流 | 网页会话 事件流 sse web | ConversationStream#observeStream ConversationStreamRoute#conversationStreamRoute ConversationRoutes#conversationRoutes | ConversationStreamTest ProjectRoutesTest |
| ACP 会话 | acp 远端代理 权限卡片 | AcpControls#AcpPermissionDialog AcpTurnHost#send AcpBackend#run | AcpTurnHostTest |
