# 产品内核独立化：施工路线

**目标**：无需编译 `:app`、启动 Android 应用或连接真实供应商，即可验证会话操作、执行、提交与恢复。现有客户端继续可用，换界面不用重写业务规则。各专项组合后，[同一条规则不再由多个入口分别维护](architecture.md#9-如何判断一次架构调整是否值得)。

## 施工地图

**[D05 整体验收](session-collaboration-design.md#d05-最小入口与整体收官)已通过。** P3（K10 含 S0 至 K13，`6f5900e7`）已独立验收。P4（K14–K17 含 S0 和审批返工，`803f5fa4`）已主审通过。P5（K18–K21 含 S0）停在 K21，**待主审整体验收**。按下述行为与同一提交的常规 CI、打包和三组离线设备结果核对。未做 K15 并行试点、真实协作试用或真实 ACP 交接。

| 阶段 | 施工顺序 | 审阅停点 |
| --- | --- | --- |
| P3 会话状态与持久化 | [K10 提交与 S0](#k10-定型会话状态转换与提交确认) → K11 资源 → K12 Room → K13 存储接入 | **K13**：真实存储验证提交、恢复与资源归属，设置来源可替换。 |
| P4 执行与能力边界 | [K14 执行资格](#k14-明确执行归属与派发资格) → K15 工具 → K16 请求 → K17 调度 | **K17**：从正常入口切换执行目标，开轮、接手、终态有统一依据。 |
| P5 宿主剥离与整体复核 | [K18 ACP](#k18-分离现有-acp-适配) → K19 宿主 → K20 Runtime → K21 收官 | **K21**：独立回归和 App 集成都成立，交整体审阅。 |

接手先读共同约定和获准批次，以开工时的主线与实际消费者为准，[已完成批次](#已完成批次留下的约束)按需回查。「下一批」只做一批，「下一个里程碑」到所在专项或主线的下一停点。提交和 CI 不能代替独立审阅；缺验收结论先补审。各专项单独授权，主线串行，只有 [K15](#k15-提取具体工具能力) 可按条件试点并行。

[上下文评测](context-management-design.md#并行约定)与 [Google 搜索兼容](google-search-design.md#与内核工程的分界)不阻塞主线。真实调用与源码外发逐批另行授权。[跨实例能力](product.md#6-平台定位与可迁移性)、通用 SDK、前端重写、真实 ACP 历史交接与精确分叉、[子 Agent 上下文](todo-subagent-context.md)、[新装目录](todo-initial-configuration.md)和长期记忆重构不在本轮。

## 共同约定

- **先改职责，再搬代码。** 遵守[六条底线](architecture.md#六条架构底线)和[编译方向](architecture.md#3-逻辑协作与编译依赖)。从实际消费者确定契约，依赖清楚后可提前成组迁移。不用双写、全量公开、全局定位器、完整对象回指或共享源码绕过依赖。Runtime 可用无 Compose 的 Android Library。
- **保留行为，不冻结旧实现。** 纯迁移不改算法、序列化名、默认值、存储位置或 schema。按[提交与兼容](architecture.md#7-提交恢复与数据兼容)保留原件，配置迁移或重写前保存原始字节快照；新建、旧值补齐、显式重置与损坏保护分开。保留 `onCheckpoint → StepCheckpointed → session.checkpoint` 同步屏障，失败不派发，中断不自动重放。改变既定保证、兼容或权限先确认。
- **审阅和返工看整条链。** 用脱敏或合成样本固定下游结果，生产路径有等价覆盖再撤旧断言。抽一个真实消费者核对：谁决定、旧判断在哪退出、还依赖 App 做什么？同一规则仍需多处同步修改，归回负责批次；不同授权和提交时点不强求一致。沿用原停点，不增报告。
- **检查随实现迁移。** 同批核对本地与 CI 任务、测试清单和过滤、报告、Gradle 输入、边界检查及导航。按 [AGENTS.md](../AGENTS.md) 和[业务验收选择](../tools/FAST_CHECK.md#业务验收选择)执行；涉及执行与历史存储的跨组件重构收官，同一最终 SHA 验常规 CI、`room`、`smoke`、`originals`。编译不算设备通过，未验项单列。

### 主会话上下文的迁移边界

复用 C 系列已验收的选择与计量对照，只拆妨碍独立判断、提交和验证的耦合。不重选策略，不全面拆分 `ContextHistory`，不预建材料库、依赖图或增量索引。若反复超出偏好、资料移出又恢复或交接丢条件，用已获准读取的[研发记录](context-management-design.md#c051-上下文策略研发记录)还原当时决定，提炼脱敏反例；不默认采集或增加模型调用。

## K10 定型会话状态转换与提交确认

D05 整体验收并另获 K10 授权后，先核对归属和状态转换，再定 `ConversationStore` 契约。S0 随批复验，不增停点。

### S0 工作归属核对

[工作](architecture.md#工作作用域设计目标)可以跨执行，同一回答也能处理几项工作。用两组样本检查，不把工作等同于回复、执行或整理阶段。

- **来源**：客户端 v2 同一步因输入过长重试，采纳响应声明两个同名调用，结果逆序入史。从 `LocalResult.callId` 经 `HistoryCandidate` 找到声明、`ModelResponse`、`attemptId`、`stepId` 与执行。两次尝试仍是一步。D05 报告也要追到发起分支与具体调用。
- **使用**：两项调查共用同一版原文，分别核对重开定位（K13）、读取来源与实际出站（K15–K16）、接手（K17）和独立回归（K20–K21）。

只补会丢失来源或导致误判的缺口。不为默认根范围建表、写恒定 `scopeId` 或增设事件总线；显式归属和按工作整理留给 [S1、S2](#内核独立化后的工作作用域)。

### 提交与恢复

1. **状态转换**：对照 `ConversationSession` 的原件追加、队列入史、`writeContext` 与按列保存。`committed` 是内存最新值，预览只展示，主事务成功才确认相应写入。收拢确认、回滚与并发合并，不要求统一发布时点，也不让各调用方重复维护字段清单。
2. **读写契约**：沿 `ConversationSession.loadStored` → `ConversationStore.read` 和 `flush/checkpoint` → `ConversationRepository.commitConversation` 检查。Runtime 基于最新状态决定配置补齐、恢复和确认基线；存储负责读写、写前保护、主事务和提交后维护。不重套模板、不恢复聚合写入，索引或清理不阻塞工具继续。
3. **使用已确认的结果**：`SessionContext.onDurableStep` 直接区分已确认的模型响应与本地结果，不从气泡或 `stepCount` 猜。`session_state` 只在匹配已落盘的本地结果后提交笔记，「下次带上」只由采纳的模型步骤消费。交接预占不算采纳摘要，切分支使旧预览失效。

**验收**：挂起一次写入，期间改另一个字段，分别让前次写入成功和失败。新修改不能被旧确认吞掉或被回滚覆盖；对照内存、重开结果和下一次保存。主事务失败不发布未确认的维护结果，下一工具零派发；派生维护失败不重放已提交步骤。复验 [K07.1](#k071-普通排队输入的可靠保存与恢复) 交接。用 `OriginalTurnTest` 等走当前 v2 路径，`ConversationCheckpointPersistenceTest`、`ConversationIndexRecoveryTest` 中仅跑旧驱动的样本只作对照。

## K11 理顺分叉、删除与资源回收

从 `ChatService` 与 `DatabaseConversationStore` 的装配反查（已撤下 `sessionLookup`）：会话协调分叉选源、停止与草稿归属，存储执行复制、读写和清理。只提供清理所需的引用或忙碌事实，不让存储持有 `SessionManager` 或经回调遍历可写会话。

- **分叉**：在原件已发布到内存、尚可能回滚时发起复制，再让源写入失败。不能把未确认的结果写入新会话。选取有效的已确认前缀或拒绝过期操作，不静默换候选。分叉不转移待发工作或授权。
- **永久删除**：沿页面、`ChatService`、`ChatDraftManager` 追到事务。保持归档状态复核、与恢复互斥及必要的停任务顺序；删除失败不能因入口提前清空而丢掉原草稿和附件，成功后迟到回调不能复建。仅归档不停止任务或撤销队列。
- **回收**：把 `ConversationReferenceCleanup` 的辅助记账与主提交分开。保留最后引用解除后的正常回收途径，不指定必须沿用预写日志或改做全盘扫描。核对旧待清记录、失败重试与中断，按[风险边界](architecture.md#当前阶段的风险与确认边界)处理；不得因简化而误删或放宽托管路径校验。既定保证若需降低，先确认。

**验收**：排队、提交中、历史、待发补充、草稿或分叉复制仍用到同一附件时不早删；删除模板或文件夹也不能误删。在 `BackupManager` 取快照与复制文件间触发清理，不能悄悄生成缺件的成功备份。引用不明不清理。由内核先判可见性，`ConversationHistoryReader`、`ToolOutputStore` 按范围回读新旧有效引用，失效引用不误指。看 `ConversationForkTest`、`ChatDraftManagerTest`、`ConversationReferenceCleanupTest`、`ToolOutputStoreTest`。

## K12 搬迁 Room 与既有数据库入口

将 `AppDatabase`、DAO、迁移链和必要值类型移入 `:core:storage`。解除 `LightConversationEntity` 与仓库文件、`ConversationReferences` 与设置定义的反向依赖。`WorkspaceEntity` 的挂载、目录和 SSH 行为不带入 Runtime。保留 `AppDatabaseFactory` 和备份校验路径；KSP、Gradle 和迁移测试使用同一份历史 schema。

**验收**：以 K12 开工时 `rikka_hub` 实际版本和完整迁移链为基线，搬迁前后版本和全部历史 schema 不变。核对 `ArchitectureBoundaryTest` 冻结范围以外的文件；保留 `Migration_38_39_Test` 及后续迁移链。用隔离样本沿正常打开与备份校验入口复验 `SQLiteConfigurationTest` 的[损坏保库规则](upstream-stability-fixes.md#数据库报损坏时保留原件)，不能绕回默认删库回调。

## K13 接入核心持久化实现，保留可替换的设置来源

从 `ConversationNodeReads` / `ConversationNodeWrites` 入手，将会话仓库、附件与归档接入 `:core:storage`。用真实存储复验 K10–K11 的并发确认、队列交接、委派接收与结果去重、分叉和删除失败。区分未找到、局部损坏与索引失效；读失败时保留原件、隔离影响，不能写回空会话或按无引用清理。

- **设置**：完整设置可留在 App，外层将单一设置来源接入 [K06B](#k06b-让实际执行脱离原预设与完整-settings)。核对 `SettingsBindings` 与 `PendingRestore`，保留 `settings` 单实例、`providers` 等键、旧配置与引用校验、草稿和备份恢复顺序。`upload`、`conversation_tool_archives`、`chat_drafts` 寻址及备份协议不变。区分供应商列表未存和主动清空，不补回已删除的渠道；旧记录缺 `keepRecentAgentSteps` 取 8，显式 0 仍自适应。
- **[S0](#s0-工作归属核对) 与[回读](mechanisms/context.md#回读原始证据)**：用 `OriginalHistoryTest` 核对逆序结果和同文候选，旧调用、结果和笔记不串入新回答。同一回答两次相似调用只整理一个，重开和分叉后按坐标、版本和配对回读，不重跑工具。排除交接证据后，旧引用不可读、相关交接与副本不再发送，独立阶段不受影响。

**P3 复核入口**：`ConversationSession` 确认 `ConversationWrite` 的实写快照，`mergeAfterWrite` 处理等待期间的修改；`SessionContext` 消费原件回执。配置规则在 `completeConfiguration`，App 仅提供对应旧预设的投影。`DatabaseConversationStore` 只接收只读引用事实；分叉从已确认前缀复制，备份与分叉在 `AttachmentCopies` 内完成，清理遇忙保留原有待清记录。Room 唯一 schema 目录为 `core/storage/schemas`，冻结到 43；文件 SQLite 的接线在 Storage 测试夹具，跨会话和正式组装仍由 App 回归。

**P3 验收**：换设置来源仍能驱动同一决策，无需完整 App 设置。旧样本修改、重开后保留候选、来源和供应商，不依赖原模板；沿真实字段核对存储不重复会话合并规则。看 `SettingsRecoveryTest`、`ConversationNodeWritesTest`、`PendingRestoreTest`。复核[附件路径限制](mechanisms/conversation.md#消息历史与旧库恢复)，不改写原件。实机只在获准且已完成 H05 切换的环境正常覆盖安装，查旧会话、附件/归档与供应商；未切换的日用库仍按 H05 处理。

## K14 明确执行归属与派发资格

先从 `ConversationSession.controlledCall`、`subagentOwnership` 和委派开工收拢归属判断。任务槽、会话与候选、已保存调用和当前授权各有用途：原目标审批后可换槽续行，旧任务不能凭回复相同写回。保留各自复核时点，K15–K16 共用，K17 再统一调度。工作身份不授予执行权。

再沿 `ChatToolFactory`、`Tool.boundTo`、`ApprovalGate`、`LocalTurnScope`、`ChildAccess` 接入。内核决定暴露范围、资源绑定和动态复核，实现方提供环境事实、操作要求与执行。共享实际工具表，保留单项撤权与同步屏障。切断 `LocalTools → Lazy<ChatService>`，不用完整门面代替；历史、状态、交接和委派语义留在内核。

**验收**：

- **宿主**：从 `Choice.Shield` 查到派发，分开会话授权、设备能力和操作审批。查询不申请权限，Runtime 不读 `HostPrivilegeManager` 或渠道构建标志。等待授权时切工作区，旧回调不开通新权限；只读不暴露 `android_shell`，撤权后旧工具表不能再派发对应的特权操作。
- **审批**：复用 R1.1，v2 原绑定有效时重开、批准只派发一次；绑定变化或导入的 v1 待审批记录均零派发。外部记录、原生权限应答不变成本地调用。看 `AgentLoopTest`、`TurnEngineTest`、`SubagentRuntimeTest`。
- **状态**：`session_state(processed)` 只表达建议，仍走 K10 提交，不解除用户保护、不直接裁剪或授权交接。看 `SessionWorkTest`。
- **委派**：撤权后不能再派新工单。沿 `PendingTurnStart` 核对已接收未开工的任务：撤权后不再外发 OCR、自动摘要、重试或主请求；开工后按目标自己的绑定推进。诊断不借协作权限，委派不跳审批，迟到报告不重复开轮。K16 复验出站。

K14 后按[协作试用证据复查](session-collaboration-design.md#k14-后复查)，不自动扩项或推迟 K15。

## K15 提取具体工具能力

建立工具实现模块（`:tools` 为逻辑名，目录与 `tools/` 脚本分开）。先接 `WorkspaceTools` 和 `BackgroundShellManager`，再按搜索、MCP、设备、诊断等调用链迁移。宿主装配服务和渠道限制；Runtime 只取工作区事实和受限操作，不收完整实体、设置或 DAO。主任务和只读子任务共用实现不共享授权，翻译、OCR 不必创建会话。

- **读取**：`HistoryMaterials`、`RoutineIndex` 共用 `materialSource`、`executionScope`、读取范围和回执事实，Runtime 分别决定重复、合并和保留。用 `HistoryMaterialsTest` 对照同源同页、换工作区读同路径、分页和归档预览，不混来源或冒充全文。不要求全改格式，不用现配置补造旧来源。
- **Shell**：本地 `host-sh` 经 `RootfsPatcher`、`HostBridgeDaemon`、`HostQueryEvaluator` 限只读、非 Root。`LocalTools` 的 `android_shell` 单独核对命令策略、审批和身份。可共用 `HostShellExecutor`，不共享放行结论；桥接与执行不进入 Runtime。

**验收**：对照关闭、只读、允许 Shell 三种会话选择，检查真正暴露的能力和执行身份，覆盖后端不可用与撤权。参考 `HostQueryEvaluatorTest`、`ShellPolicyEngineTest`。同一路径在主会话和受限子任务中遵守各自边界，停止目标正确。看 `WorkspaceFileToolsTest`、`SubagentSourceTest`、`PhoneUseToolTest`，保留 CI 的宿主环境专测。

**唯一可选的并行试点**：串行跑通工作区读写和后台任务、固定契约后，须有 K15 施工及协作授权、可用目标与独立工作树，才由设计会话决定是否拆分搜索/MCP 与设备工具。重合过多或仍需用户传话则串行。各线限定目录、测试和返回提交，不各自推 `main`；Gradle 跨树串行。单一集成方负责公共契约、`ChatToolFactory`、`AppModule`、Gradle/CI、审差异与合并验证。按委派、分支和提交核对乱序回报，单线交回不算整批通过，定向返工。未试点注明未验，不阻塞 K15。

## K16 让客户端驱动的模型循环脱离具体宿主

沿 `ChatRequestFactory`、`SessionContext`、`prepareStep` 追到模拟服务，复用 K14 的归属判断和 K15 的工具事实。Runtime 决定输入、提示变量与维护时机；模型、媒体、设备环境与用量落盘从外部注入。不改 C 系列策略、预算或工具循环。保持单收集器，逐项确认不是整批完成，维护不另起生成；不让子 Agent 和记忆整理承担主会话持久化。

- **选材与硬限**：沿 `ContextManager.prepare` 核对[候选与出站](mechanisms/context.md#资料事实与选择)。只换 `ResourcePolicy` 或 `InformationPolicy` 可改变请求，不改原件。拒绝伪造交接或折叠半组；对照只引用结果、整组折叠和换协议的实际参数、结果与引用。空闲估算不转附件、不放行。即使关闭自动整理，最终编译结果仍验输入与字节硬限。看 `SelectionBoundaryTest`、`RequestPreparationTest`、`ChatInputGuardTest`。
- **[S0](#s0-工作归属核对)**：同一回答调查两个问题，第二个仍需第一批原文。交换并行完成顺序，结果仍归声明步骤。固定原件，改变 `SessionWork` 活跃引用或用户保护，核对来源不变、提示不等于固定或必发。`end_phase` 清阶段状态，不删除原件、解除用户保护或代替工作结束。
- **重试**：沿 `GenerationDispatchTest` 验 HTTP 状态与服务码。明确拒绝过长且可恢复时，同一步只重做一次本地准备，投影确实变小才重发，不重复取补充、跑工具或付费交接。流式和非流式的 429/502 即使提及过长也不触发缩减重发；已有输出、用户取消、工具结果未知分别核对，不靠文案推断。
- **绑定与计量**：复跑 [K07 推理对照](#k07-收敛会话入口与状态所有权)和 K14 准备中撤权，核对首发与重试实际去向。下轮选择和目录刷新不改变本轮绑定，不应使 `requestKey` 无故失效；连接、权限变化须复核。无工具摘要沿用独立参数与计量口径。关闭 C05.1 记录、移除诊断与文件实现仍能判断、计量和提交，开启后可对应同一步的选择、重试与用量。

**验收**：一次多工具回复经历交接后仍在同一轮继续；带补充重试时，维持 H02 的步骤输入边界，不让摘要或子任务消费主会话补充。独立子任务沿用自己的授权、预算和证据范围。看 `AgentCompactionTest`、`TurnEngineTest`、`UsageRecorderTest` 及开工时的子任务预算回归。

## K17 定型主执行的调度、接手与收尾

**谁能开下一轮。** 对照 `ChatService.dispatchInbox`、`ConversationInbox.takeNext`、审批续行、诊断与 `SessionCollaboration.dispatch/deliver`。各入口标明输入来源和所需回执，Runtime 按各自权限和 K14 的归属规则统一裁定接收、占槽与释放。普通输入可排队，直接委派遇忙不能抢槽或插队，补充不另开轮。不要让每种来源自己拼忙闲条件、安装任务和处理迟到释放。在队列暂停、等待审批和旧任务收尾时分别让消息与回报到达，核对谁实际开轮、哪些输入保留和派发次数。同一会话至多一个主执行，不另建持久化 Task。

**本轮由谁接手。** 沿 `ConversationTurnCoordinator.sendQueuedMessage/runTurn`、`PreparedTurn`、`TurnBackend` 到 `AcpTurnHost.send`，包含连接前和终态后。会话拥有排队、可见性与提交权；查询与派发依据同一选择，派发前再核对。客户端用 Provider 目标与执行段，原生智能体可接管整轮，只消费允许的输入、报告事件和续接结果，不再套 `AgentLoop`。沿用 K07.1 的不同入史时点，不按协议派生会话种类。

**什么已经结束。** 沿 `TurnEngine` 的终态提交、`onOutcome`、协作回报与 `onCompleted` 核对[主结果与辅助失败](architecture.md#失败事实与恢复决定设计目标)。分别注入终态写入失败和保存成功后的辅助处理异常：前者不能报成功，后者不改判生成失败，不重复回报、重放或误停后继队列。审批等待、暂时暂停不是最终交付。复用 `SessionCollaborationTest` 的后处理失败样本，保住报告正确且仅一次，不固化两个消费者对主结果的相反判断。

**[S0](#s0-工作归属核对) 接手。** 原目标审批后续行，仍分得清原声明与实际派发各自所属的执行。换模继续同一调查不继承旧授权，不拿最后一次 `ExecutionStart` 覆盖此前来源；重新生成不继承旧候选独有的笔记。一次委派交回后还可另行授权返工，报告不代表总体工作完成。

**P4 验收**：保留本地跨模型接手回归；另经正常选择和发送入口在同一会话模拟 A（客户端循环）→ B（协议端维护续接状态）→ A。B 只拿允许的输入，回到 A 后可用 B 的可见回复，远端记录不变成本地调用，失效的续接或旧审批不可复用。补充只交给匹配的客户端执行，原生补充另议，不用停止重发模拟。直接轮换三个 `TurnBackend.run()` 不算通过，也不承诺真实 ACP 已能交接。若后端或入口仍各自裁定主执行归属和终态，在本阶段解决。

## K18 分离现有 ACP 适配

**入口**：`AcpSessionTransport`、`AcpConnection`、`AcpBackend`、`AcpMirror`、`AcpPermission`、`AcpSessionBinding`。

只把现有连接、协议帧、远端工具镜像和权限响应移到 `:acp`。宿主启动工作区，协议报告事实，K17 的会话路径决定是否接手、入史和重绑。协议侧拿不到可写 Session，`TurnEvent` 不回指连接或权限处理器。启动前落盘使旧绑定失效，加载失败保留原件，同意授权前经过同步屏障，仅在匹配的完整终态已确认后重绑。重绑失败不能复用未确认的句柄，也不抹去已保存回答。停止或断连不重放，历史回放不二次插入。保留实际能力限制和适配器源码边界检查。

**验收**：`AcpTurnHostTest`、`AcpBackendTest` 的既有协议样本能区分首次发送、正常续聊与断连失效；停止后旧卡片不能再授权。不需要真实 CLI 才能验证本批。

## K19 剥离 Android 运行环境和装配

**入口**：`ChatService.launchGenerationJob`、`PostTurnCoordinator`、`AppModule`、`ChatGenerationForegroundService`、`ChatNotificationManager`、`CrossSessionCoordinator`。

前台保活、通知、应用作用域来源、资源文案、渠道与系统服务归宿主。会话引用、任务归属、取消和后处理时序归内核，复用 K17 的主结果。App 注入实现，不用 Koin 或 Application 做全局入口。语音、悬浮窗、Web、诊断、后台任务和启动恢复连接同一实例。

**辅助写回只核对自己的目标。** 挂起自动标题生成，用户手动改名后再返回；另让旧建议在切分支或新一轮后到达。即便会话未被替换，也不能覆盖新标题、把建议挂到别的回答或重开主执行。用真实写回点验证，不给所有辅助任务复制主执行的完整状态机。

从 `AppModule` 反查宿主特权装配：Shizuku、Sui、Root 的探测与系统授权、渠道限制、`HostBridgeDaemon` 生命周期和 `HostShellExecutor` 接线归 Android 宿主。保留会话选择和授权语义，不为去除平台实现依赖而改写旧配置。以不提供宿主特权的实现替换后，内核不依赖具体后端仍能判定能力不可用，普通聊天与非特权工作区操作不受牵连。

**验收**：沿 `ChatGenerationForegroundService.onTimeout` → `ChatService.stopExecution` 核对 K07 的停止归属。宿主可结束服务；要停止执行则交 Runtime 核对身份。A 释放后 B 已开始才收到 A 的超时，B 和新队列不受影响；仍匹配的超时按原策略处理。切离聊天页不误停生成，后处理只执行一次。看 `ConversationSessionManagerTest`、`PostTurnCoordinatorTest`、`ChatFloatingTrackerTest`。到这里换宿主只换平台能力；若 App 仍裁定执行、授权或恢复，先解决，不能留给 K20 搬迁。

## K20 迁入 Runtime 本体与独立回归

**入口**：`ConversationSessionManager`、`TurnEngine`、`SessionContext`、`ChatService` 剩余业务部分、`FakeConversationStore`、`TurnEngineTest`。

按已定边界成组搬迁，保持入口和行为。内核组合测试从生产的会话操作入口发起，只替换外部能力。对照施工前 `SessionCollaborationTest` 自行组装开轮和 `LegacyTurnFixture` 驱动旧流程的用例：让正式代码决定出队、占槽、请求准备和收尾，不能让夹具代做。保留确有兼容价值的旧样本，当前保证已有等价覆盖后撤掉多余驱动。

`TurnEngineTest` 等依赖 Web DTO、ACP 协议、Shell、Room 用量记录的场景留在对应集成侧。不以 `testImplementation(:app)`、共享源码或扩大生产可见性解决测试依赖。

**验收**：只请求 Runtime 的实际单测任务，确认不编译 `:app` 也能跑会话配置、发送、预览、同步提交、失败恢复、D 系列跨会话派发与结果接续及 K17 的切换场景。用真实状态机覆盖 H 的候选与补充、C 的上下文选择、K07.1 的入史交接和重启暂停；真实 SQL 原子性和设备行为另在存储、宿主侧验证。再由正常 App 检查验证装配。只看 Gradle 任务计划不算跑过；此处不要求已有独立服务器宿主。

上下文独立回归至少走通一次「并行工具结果已提交 → 下一步准备与本地整理 → 模拟出站 → 采纳响应」。替换外部服务，不替换选材、编译、计量和提交决定。固定仅本地授权，对照超过期望但仍可发、受保护材料超出严格上限且无合法方案两种输入：前者不因偏好直接阻断，后者主请求零派发，两者都不另发摘要请求。

## K21 复核整体架构与交付结果

从 `settings.gradle.kts`、`tools/fast-check.sh`、`tools/pre-push.py` 和 CI 报告复查依赖与测试覆盖，删除临时转发、重复映射和多余公开入口。更新[生成链路](references/chat-generation-pipeline.md)、机制说明与导航，不为目录美观批量改名。

**完成标准**：独立回归和 App 集成都成立，分别说明各自验证的保证。换观察者和配置来源不改变业务决定，没有绕开内核的写入或依赖页面、具体 Service、全局设置的执行裁决。不要求清空 `:app`、纯 JVM 或替换 UI。

**跨批验收**：用同一场景串起前序保证。

1. 迁入的会话删除来源模板后按原配置新开 v2 执行。A 并行读取，用户补充限制并另排一项，改选下轮 B。A 下一步重试不改投，补充只记一次。在已有提交结果的可续断点中断重启，队列保持暂停。
2. 显式由 B 接手，不继承旧授权。核对实际输入、工具派发次数和来源，手动恢复队列不重放。对照 A 更早两个独立批次的自动引用与用户固定材料：B 按自己的协议和容量准备，临时回退不改用户选择，仍可回读当时原件，不拆刚返回的并行组。
3. 串联 C04 与 D05 的交付和返工。报告经整理、换模、重开、分叉仍是证据，不变成用户决定或新授权；旧后台结果和停止请求不作用到后继执行。

**[S0](#s0-工作归属核对) 收尾**：脱离页面和旧 `AgentLoop` 仍能定位采纳的尝试、调用与接手位置。用 K16 共享原文区分产生来源、当前引用和实际出站，不推断未记录的工作切换，不要求保存完整请求。将来新增工作记录正常；若必须重写派发、恢复或原件配对，检查哪些职责被错误合并。

**到此停下，交整体审阅。** 审阅时推演[队列暂停时单发纠正消息](todo.md#探索-队列暂停时能否先单发一条纠正消息)，不实现。若各端都要重判占槽，或存储也得知道何时能开轮，归回负责批次。局部优化与未承诺能力不阻塞收官。按[文档维护规则](README.md#如何使用与维护这些文档)核对长期知识、剩余需求和计划退役。

## 内核独立化后的工作作用域

K21 整体验收后另行授权，先做 S1 再考虑 S2。两者都不是 K 系列交付条件，也不要求提前重做子 Agent。

- **S1 显式工作归属**：先让一项调查能在当前分支开始、结束、恢复并留下可定位的成果，不依赖自动压缩。切换经提交后从下一逻辑步生效；对照暂停续行与重新生成，前者能找回原工作，后者不继承被替换候选独有的工作。事后归组不改写产生来源。
- **S2 按作用域管理上下文**：再让已完成工作的材料可整体收起、按需展开。用两项调查共用一份原文验收：收起第一项时第二项仍能直接对照所需片段；重新展开只回读获准的当时版本，不重跑工具。

## 已完成批次留下的约束

以下是回归依据，不是待施工清单。P1 与 R 已完成。P2 已验收： K06A–D → C01 → [H01–H05](message-history-design.md#施工地图) → [C02–C10](context-management-design.md#施工地图) → K07、K07.1、K08、K09。后续协作进度见[施工地图](#施工地图)。

- **K01–K05.1**：记录归 `:core:model`，通用循环归 `:ai:engine`，协议、HTTP 与媒体编码归 `:ai`。`ProtocolReplayBudgetTest` 对照实际出站和计量：Responses 账号不漏算、剥离签名不多算、上传回退内联仍验整包上限；估算不上传。
- **R1–R4**：保留[换模接手与历史回放](references/chat-generation-pipeline.md#换模后继续同一条回复)。同一回复 A → B → 重开 → A 及中间节点重答，按实际连接核对来源和用量，不越过候选、不重派旧操作。
- **H、C**：H05 已完成真机升级与历史检查。[一次性导入例外](message-history-design.md#旧数据的一次性取舍)只适用于旧资料，不要求恢复旧执行。新 v2 原件仍须验证引用、补充、审批和中断恢复。用 [C01 同负载基线](context-management-design.md#c01-让实际请求和空闲预览有可替换的计量入口)对照真实请求与估算。

### K06 会话独立化与 Runtime 配置契约

会话持有配置，预设只是来源。现行行为、旧样本与测试入口见[会话机制](mechanisms/conversation.md#核对实现)。

#### K06A 固定会话配置基线与旧数据兼容

用已有 `defaults` 的旧会话和已保留草稿，升级后先删模板再首次打开。核对基线、手动覆盖、被屏蔽的提示词、附件和模型归属；再次补齐不改已独立值。缺项不改绑，损坏保留 `originalConfig`，不恢复权限。见[草稿与升级](mechanisms/conversation.md#从草稿开始保存会话选择)。

#### K06B 让实际执行脱离原预设与完整 Settings

删除来源模板后，配置与资源齐全仍能生成、继续、压缩和委派。核对启动与备份恢复、聊天与摘要的[有效参数及敏感配置](mechanisms/conversation.md#哪些配置会跟着预设变化)。批量预览不调用模型，单条摘要预览会调用；确认前换目标需重验。普通聊天不依赖记忆，共用记忆库不开放原文；整理、查询和回读都受当前授权约束。

#### K06C 应用预设与会话提示词编辑

新建偏好只记该预设首发实际绑定的模型和渠道，不取后续选择。[切换预设](mechanisms/conversation.md#切换重用与删除预设)不改投、不重插开场消息、不转授敏感能力。对照手动提示词与默认值；搜索默认变动使合并结果变化时旧预览失效。只重置工具不改提示词和生成参数。

#### K06D 空间回归文件夹

[文件夹](mechanisms/conversation.md#文件夹只负责归类与新建位置)只管归类和新建位置。Android 和 Web 新建不再继承旧空间默认项；移动和删除文件夹不改变会话已有的指令、工作区与权限。

### K07 收敛会话入口与状态所有权

各端经同一运行时操作和观察，不持有可写会话、不直接取消 Job。收藏只有一个写入口。A 生成中选 B，补充仍只交给匹配的 A，普通队列开轮才选目标。重连不补发，定向停止不误停后继执行。保留立即操作返回前的占位，区别审批回执与生成完成。

[推理对照](mechanisms/provider.md#推理选择和实际请求)：同名不同连接、兼容模式和自定义覆盖下，比对查询、用户选择与最终出站。保留 ChatGPT、Grok 账号档位；未知不等于不支持，未指定不等于显式自动，不从模型名猜测。查询不发请求。

### K07.1 普通排队输入的可靠保存与恢复

- [普通输入](mechanisms/execution.md#从输入到一轮执行)按稳定身份保存顺序、正文、附件与是否回答。编辑队首不让后项越过，保存失败不吞输入。只恢复最后确认的本人排队项；通知、诊断代改、委派和补充不转成普通输入，回执与临时授权不恢复。
- 用两条同文不同身份的输入，含附件与仅添加项。取出队首后或主事务失败时重开，原项仍在；事务成功但回执未到时重开，该项只在历史中。入史与移除队首同次提交，重启暂停，手动恢复前零派发。再验编辑、撤回、附件共享、换模与重复恢复。
- 对照本地 `commitQueuedMessage` 与 `AcpTurnHost.send`：ACP 首发可在握手前入史，续聊可在握手成功后入史。握手失败只保留一份尚未入史的输入，已提交的不回队。恢复队列不等于继续回答。见 `ConversationInboxTest`、`ChatSendControllerTest`。

### K08 以现有 Android 页面验证界面可替换

换观察者仍能区分本轮 A 与下轮 B，进度、待决项与恢复操作不靠旧组件。切页不同于重启，聊天与导出来源一致，增量预览不写回。只打开控件不改用户值，例如最大档位 40 不能覆盖另一端设的 60。见 `ConversationPreviewTest`、`TimelineProjectionTest`。

### K09 拆开 Web、诊断和会话业务

同一操作共用业务结果，不共享权限。HTTP、DTO、SSE 编码留在外侧，确认修订与采样预览分开。只改水位或旧端重开 `enabled` 不重置其他字段、不把仅本地整理变成付费交接。提示、单次尝试失败和整轮失败分开。

[诊断](conversation-debugging.md)代发不冒充本人补充。记录不等于授权，撤权后不能继续翻页，Web 不获得研发记录、连接或凭据。普通会话不依赖诊断。见 `ConversationStreamTest`、`WebSettingsTest`、`CrossSessionCoordinatorTest`。涉及 `web-ui` 先读其 `AGENTS.md`。
