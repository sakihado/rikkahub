# Kotlin 代码导航

在目标工作树运行，不用先读整张表。脚本以自身所在仓库为准，查磁盘上的 `.kt`（含未提交修改），不建索引。需要 Python 3.9+ 和 Git；推荐安装 `rg` 和支持 `outline` 的 `ast-grep`，两者都可选。

```sh
python3 tools/code-nav.py locate '工具之间有空气泡'
python3 tools/code-nav.py symbol generationOverrides
python3 tools/code-nav.py impact TimelineProjection --limit 8
```

- `locate` 按字面关键词选出最匹配的一行，入口从左往右读。先试操作或界面文案；跨层问题分开搜，如「工具审批」「断点接手」「Web 会话流」。没命中时用 `rg` 查文案对应的资源名和调用方；知道标识符就用 `symbol`。三条命令默认最多列 12 条，`--limit` 可设 1–40。
- `symbol` 查单个 Kotlin 标识符（区分大小写）；`impact` 另列引用候选和相关测试。不是编译器调用图：同名、注释和字符串可能误命中，别名和间接依赖可能漏掉。
- 输出仓库相对路径和当前行号。`ast-grep outline` 可用时给出定义范围，否则只给声明候选行。用 `sed -n '起,止p' 文件` 或 `workspace_read_file` 的 `offset` 和 `limit` 读局部。回归问题可先 `git log -G '符号' -- 文件`。

## 功能路由

这张表也是脚本的数据源。各列用空格分词；入口写 `文件名#符号`（省略 `.kt`，文件与符号同名时只写文件名），测试写文件名。入口和测试文件名在仓库内须唯一；遇到同名文件，表中列唯一的调用入口，具体函数用 `symbol` 查。只记录稳定入口，不存行号。测试是排查建议，不代表默认构建一定覆盖。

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
| 输入排队与入史 | 排队 队列 入队 出队 队首 待发送 输入来源 后台通知 仅添加 编辑队列 | MessageQueuePanel ConversationInbox#takeNext ChatService#dispatchInbox ConversationTurnCoordinator#sendQueuedMessage ConversationTurnCoordinator#commitQueuedMessage AcpTurnHost#send | ConversationInboxTest ChatSendControllerTest ConversationCheckpointPersistenceTest AcpTurnHostTest |
| 停止生成 | 停止回答 停止回复 停止按钮 取消生成 停止输出 草稿误发 | ChatComposerBar#SendButton ChatSendController#decide ChatPage#submitInput ChatService#stopGeneration | ChatSendControllerTest ChatInputStateTest ConversationSessionTest |
| 聊天控制面板 | 控制面板 控制栏 上下文设置 上下文维护 面板设置 controlsheet | ChatControlSheet ChatControlSections#ContextMaintenanceSection ContextPolicyPicker | ContextManagerTest |
| 项目空间 | 空间 项目目录 文件夹 侧栏 预设筛选 project folder | ChatDrawerVM ProjectControls#DirectoryFilters ProjectRepository ConversationRoutes#directoryFilter FolderRoutes#folderRoutes | ConversationProjectTest ProjectRoutesTest |
| 会话记录 | 候选 选择 配置原件 上下文引用 | Conversation#MessageNode ConversationConfig ConversationContext | ConversationRecordTest ConversationUpsertMessageTest |
| 消息原件与存储 | 消息v2 消息 v2 旧库导入 消息迁移 节点读写 写集 旧消息 | Conversation#MessageNode HistoryCandidate HistoryOriginal OriginalRef OriginalHistory ImportedMaterial HistoryUpgrade#upgradeHistory Migration_41_42 MessageNodeEntity ConversationNodeReads#readConversationNodes ConversationNodeWrites#planNodeWrites ConversationRepository#commitConversation AppDatabaseFactory | HistoryCandidateTest OriginalHistoryTest FrozenHistoryTest HistoryUpgradeTest BackupManagerTest OriginalHistoryRoomTest ConversationNodeWritesTest ConversationRepositoryTransactionTest DatabaseBackupTest PendingRestoreTest |
| 消息记录 | 消息序列化 历史格式 部件版本 | Message#UIMessage UIMessagePart PartVersion#version | UIMessageSerializationTest ConversationLegacyBaselineTest |
| 执行配置与渠道绑定 | Runtime LocalExecutionTarget 目标解析 撤权 首发 | ConversationBindings#bindNew LocalResources#localResources LocalExecutionTarget LocalTurnBinding ChatRequestFactory#createContext | LocalTurnBindingTest LocalExecutionTargetTest ChatRequestFactoryBindingTest |
| 预设与会话绑定 | 预设 换预设 切换预设 应用预设 删除预设 角色切换 默认工具 | ConversationBindings#bindConfig ConversationChoices#preview ConversationBindings#rebind ConversationChoices#choose | ConversationConfigTest ConversationProjectTest |
| 配置迁移与恢复 | 配置迁移 设置迁移 旧配置 旧设置 设置损坏 配置损坏 配置快照 备份恢复 恢复备份 备份还原 | SettingsRecovery#prepare SettingsRecovery#stage SettingsBindings#checkBindings PendingRestore#apply PreferencesStore#SettingsStore | SettingsRecoveryTest PendingRestoreTest SettingsFieldsTest SettingsStoreTest |
| 会话配置与提示词 | 系统提示词 预设快照 助手配置 项目提示词 prompt | ConversationBindings#bindConfig SystemPromptVariables#resolve PromptCompiler#compile | ConversationConfigTest SystemPromptVariablesTest PromptCompilerTest |
| 会话状态 | 会话持久化 已提交 预览态 落盘 committed preview session | ConversationSession#update ConversationSession#observeDisplay ConversationSessionManager | ConversationSessionTest ConversationSessionManagerTest |
| 引擎与协议 | 流合并 请求契约 供应商配置 engine | Provider#TextGenerationParams ProviderSetting StreamChunkHandler ProviderManager | StreamChunkHandlerTest AgentLoopTest ProviderRequestGoldenTest |
| 客户端兼容模式 | 客户端模拟 客户端标识 兼容模式 渠道兼容 Codex ClaudeCode Antigravity DSH ClientCompat | ProviderConfigure#clientCompatChoiceItem ProviderSetting ClientCompat#ClientCompatRegistry ProviderCapabilities#requestProtocol Provider#effectiveHeaders ProtocolMeasurement#replayTarget | GenerationDispatchTest RequestHeadersTest LocalExecutionTargetTest |
| 历史思考与签名 | 签名 思考签名 跳过外域 保留文本 原样透传 跨渠道思考签名处理 忽略本条思考签名 回传历史思考过程 历史推理 推理项 thoughtSignature includeHistoryReasoning | ProviderConfigure#ProviderConfigureOpenAI ProviderConfigure#ProviderConfigureGoogle HistoryPayload#ReplayTarget ReplayProjection#nativeThought ReplayProjection#projectMessage ThoughtReplayContext#callSignature ProtocolMeasurement#requestHistory | ProtocolReplayBudgetTest GoogleCompatAndThoughtSignatureTest ConversationSignatureRecoveryTest |
| 回放与计量 | 请求测量 签名来源 跨目标历史投影 工具证据 附件估算 传输字节 空闲预览 上下文计量 | PromptCompiler#preparation RequestMeter#measure AppRequestMeter ContextProjection#historyTokens ReplayProjection#projectMessage ReplayEvidence#historyEvidence ReplayEvidence#serverEvidence MeasurementPayload HistoryPayload#countedHistory RequestSize#estimateRequestBytes ProtocolMeasurement#replayTarget | RequestMeterTest RequestPreparationTest ContextBaselineTest ProtocolReplayBudgetTest ReplayContinuityTest PromptCompilerTest HistoryMaterialsTest GoogleCompatAndThoughtSignatureTest GoogleRequestBudgetTest |
| 推理强度 | 模型能力 推理 思考强度 推理档位 思考预算 档位映射 ReasoningLevel | ReasoningPicker ConversationChoices#choose LocalTurnBinding#params ProviderCapabilities ModelsDevCatalog | ProviderCapabilitiesTest GoogleThinkingConfigTest ModelsDevCatalogTest |
| 模型选择与搜索 | 模型选择 选模 换模 切换模型 联网默认 内置搜索 外部搜索 执行目标 渠道覆盖 provider | ConversationChoices#choose ConversationOptions#options LocalResources#localTarget LocalTurnScope#searchCurrent ChatRequestFactory#agentRequest | ConversationConfigTest LocalExecutionTargetTest LocalTurnScopeTest |
| 断点接手 | 断点 断点继续 换模型接手 待审批 历史回复 继续执行 继续回答 编辑老消息 重新生成 继续生成旧回复 resume | OriginalTurn#startOriginalTurn ConversationSession#reserveOriginal ConversationMessages#editMessage ReplyContinuation#continuation ReplyContinuation#startBreakpointJob ReplyContinuation#ReplyClaim TurnEngine#runTurn Breakpoint#prepareForResume Breakpoint#ResumeTarget | TurnEngineTest DebugActionsTest ConversationSessionTest |
| 回复来源 | 执行来源 多来源 来源展示 接续标记 | ExecutionSegment AgentLoop#segmentsThrough ReplyPresentation#replyMarks TimelineProjection#projectBody WebDto#toDto PublicMessagePart#publicPart | TurnEngineTest TimelineProjectionTest ConversationStreamTest |
| 主请求观测 | 规模 达标率 增长 校准 前缀复用 相对计价 缓存读 跨档 | SessionContext#onDurableStep MainInputWindow#compare MainInputWindow#complete InputObservation#forChat InputCosts InputObservation#commonTokens RequestPricing#reported UsageRecorder | MainInputWindowTest RequestPricingTest CompiledInputTest ContextBaselineTest OriginalTurnTest UsageRecorderTest |
| 用量归属 | 用量 token 统计 计费 末次请求 规划窗口 | AgentLoop#withStepStats Message#lastRequestUsage ChatMessageNerdLine ConversationUsage#usageSummary InputCapacity UsageRecorder | ConversationUsageTest UsageRecorderTest TurnEngineTest |
| 生成错误与拒绝恢复 | 错误 报错 红框 失败来源 错误来源 HTTP 输入超限 拒绝恢复 流式错误 | TextTransport#streamChunks ErrorParser#isInputRejection AgentLoop#generateStep SessionContext#prepare ConversationTurnCoordinator#runTurn ErrorCard#chatErrorOrigin | GenerationDispatchTest AgentLoopTest ChatErrorOriginTest ContextBaselineTest |
| 原件执行与补充 | 执行中补充 步骤间补充 模型尝试 补充归属 原件执行 | ConversationTurnCoordinator#commitSupplement ConversationInbox#supplement OriginalTurn#selectStep OriginalExecution#OriginalStep AgentLoop#executeOriginals HistoryExecution#ModelAttempt ConversationSession#checkpoint | OriginalTurnTest OriginalHistoryTest |
| 模型生成与续写 | 模型调用 生成循环 工具执行 继续生成 续写 重试 agentloop retry | ConversationTurnCoordinator#runTurn TurnEngine#runTurn AgentLoop#generateStep AgentLoop#executeTools | AgentLoopTest TurnEngineTest |
| 工具审批 | 审批 批准 拒绝 工具授权 approval | ApprovalGate#planLocal ApprovalGate#acceptsDecision ConversationMessages#approvalTarget TurnEngine#resolveToolApproval | ConversationMessagesTest AgentLoopTest TurnEngineTest |
| 副作用与落盘 | 结果未知 工具执行结果未知 写前屏障 持久化屏障 重启重放 重复执行 工具重放 outcomeUnknown | ApprovalGate#planLocal AgentLoop#executeTools ConversationSession#checkpoint ConversationSession#writeContext SessionContext#commitContext ConversationMessages#recoverInterruptedTurn | ConversationCheckpointPersistenceTest TurnEngineTest ArchitectureBoundaryTest |
| 会话工作笔记 | 工作记忆 工作笔记 用户决定 跨阶段 进展提醒 近期批次 session_state | SessionStateTool SessionContext#onDurableStep HistoryEvidence HistoryFacts ContextPlanner#completedPrefixes ContextProjection#withWorkSnapshot ContextManager#prepare | SessionWorkTest OriginalTurnTest ContextBaselineTest StageHandoffTest |
| 上下文保护与排除 | 下次带上 单次保留 保护正文 保护工具 排除消息 重新纳入 消息可见性 | ContextCommands#applyCommand ContextCommands#afterAnswerStep ContextHistory#project SessionContext#onDurableStep | ContextV2Test StageHandoffTest |
| 上下文压缩 | 上下文裁剪 压缩 上下文预算 上下文管理 历史裁剪 摘要 context handoff trim | SessionContext#runTrackedCompaction ChatRequestFactory#compressionBindingCurrent ContextManager#prepare MaintenancePlan#planMaintenance HistoryCandidates#trims WorkloadPolicy#choose HistoryFacts#fact EffectiveTools#EffectiveTools ContextUnit#allows ContextHistory#display | MaintenanceSelectionTest SelectionBoundaryTest ContextManagerTest ContextV2Test OriginalTurnTest OriginalContextTest |
| 历史工具精简 | 混排 历史工具 结果引用 短记录 紧凑索引 局部恢复 compactReads | HistoryReplay#originalReplayLimits HistoryTrim#inspectToolPayloads HistoryCandidates#trims RoutineIndex#routineIndexes CompactReads#compactReads CompactReads#visibleIndexes ContextHistory#trimmed RequestView#restoreActive ConversationHistoryTool#createConversationHistoryTool ContextCommands#applyCommand | RoutineIndexTest CompactReadsTest HistoryMaterialsTest OriginalContextTest OriginalTurnTest ContextBaselineTest ProtocolReplayBudgetTest |
| 工具历史归档 | 工具结果截断 工具输出 归档 历史回读 短引用 conversation_history archive | HistoryArchive#wrap ToolOutputStore ConversationHistoryReader HistoryEvidence HistoryText | ToolOutputStoreTest ConversationHistoryReaderTest |
| 消息翻译 | 译文 翻译 translation | TranslationHandler#translateText PostTurnCoordinator#translateMessage ChatMessageTranslation#CollapsibleTranslationText | PostTurnCoordinatorTest MarkdownDocumentCacheTest |
| 后台命令 | 后台任务 终止命令 停止命令 后台编译 读取日志 workspace_shell_output workspace_shell_kill | BackgroundShellManager#start BackgroundShellManager#readOutput BackgroundShellManager#stop BackgroundShellManager#kill ChatService#revokeCapabilities | BackgroundShellLogTailTest WorkspaceFileToolsTest |
| 工作区文件 | 工作区 文件读取 文件编辑 执行命令 workspace workspace_read_file workspace_edit_file workspace_shell | WorkspaceTools#createWorkspaceTools WorkspaceTools#createReadFileTool WorkspaceTextPage#workspaceTextPage WorkspaceTools#createEditFileTool WorkspaceTools#createShellTool | WorkspaceFileToolsTest WorkspaceLayoutTest |
| 工作区搜索 | 文件发现 工作区搜索 列文件 workspace_search workspace_list_files | WorkspaceDiscoveryTools#workspaceDiscoveryTools WorkspaceDiscovery#WorkspaceScanner | WorkspaceDiscoveryToolsTest WorkspaceDiscoveryTest |
| 对话调试 | 对话调试 跨会话 调试授权 debug_read debug_action debug | DebugRead#debugReadView DebugActions#parseDebugCommand CrossSessionCoordinator#resolveDebugSend | DebugActionsTest CrossSessionCoordinatorTest |
| Web 设置 | Web设置 设置脱敏 字段白名单 凭据隔离 设置事件流 浏览器设置 | EventsRoutes#eventStream WebSettingsDto#toWebSettings SettingsRoutes#settingsRoutes | WebSettingsTest |
| Web 会话流 | 网页会话 事件流 sse web | ConversationStream#observeStream ConversationStreamRoute#conversationStreamRoute ConversationRoutes#conversationRoutes | ConversationStreamTest ProjectRoutesTest |
| ACP 会话 | acp 远端代理 权限卡片 | AcpControls#AcpPermissionDialog AcpTurnHost#send AcpBackend#run | AcpTurnHostTest |
