# 产品内核独立化：目标设计与施工顺序

**给接手 `Kxx` 的 Agent。** 主会话的[上下文维护](context-management.md)已落地，在当前主线上按 `Kxx` 串行施工。[M10 子 Agent 的预算与上下文整理](todo-subagent-context.md)留到内核解耦后再做，不是开工前置条件。本文按 `d3b41610` 识别依赖，不是让你回到这个提交。以开工时主线为起点，保留主动交接和手动维护等已验证行为；已有测试若与本批明确的目标冲突，先核对真实调用再调整，不因测试已绿就保留已知缺陷。

**先定停点**：`Kxx` 是单批，`P1`～`P5` 是阶段里程碑。「第一批」只做 K01；「做到第一个里程碑」是依次完成 K01–K05，验收后停在 K05。K05.1 是 P1 后的独立修复批，做完停下。接着按[Provider 施工地图](provider-continuation-design.md)完成 R1–R4，再进入 K06。`de0b6308` 是 R1 首轮提交，复审前的收尾批是 **R1.1**，不是 PR04。

**按批阅读**：`rg -n '^## ' docs/core-decoupling-design.md`，读「共同约定」「施工地图」和当前批次即可。入口列的是基线文件或符号，文件用 `fd`，定义用 `python3 tools/code-nav.py symbol <名称>`，改边界前用 `impact` 和实际调用点核对两端。按 [AGENTS.md](../AGENTS.md) 和[检查与交付](../tools/FAST_CHECK.md)执行。可参照[生成链路](references/chat-generation-pipeline.md)、[上下文机制](context-management.md)和[调试契约](conversation-debugging.md)。不需要原讨论、全仓通读或另写交接报告。

## 共同约定

**目标**：把产品内核从 `:app` 独立出来。最终能在不编译 `:app`、不启动 Android 应用、不接真实供应商的情况下，验证从会话操作到执行、提交和恢复的主链。旧界面仍可使用，交互不必变化。不是清空 `:app`、开发通用 SDK 或重写已验证的算法。

### 一段会话，多种协议

会话和分支始终属于客户端。用户选择的是下一轮由谁接续，不是把会话切成「原生会话」和「ACP 会话」。**历史事实、下一轮选择、本轮执行绑定、可失效的协议续接信息**分开处理。这是四种语义，不要求四份持久化数据。切换选择不改写旧消息或执行归属，也不把旧权限转授新目标；本轮不换目标，实际请求和派发前仍须检查撤权。

界面展示的记录、当前分支允许提供的历史、具体协议最终收到的内容可以不同。Runtime 决定可见范围和操作语义；协议适配只在这个范围内表达。需要时由客户端驱动 `AgentLoop`，也可由协议端完成一轮，不套第二个循环。保留现有 ACP 发送、授权、失效和重置规则；**不实现本地与真实 ACP 之间的历史交接**，不自动外发本地历史，不做远端分支映射、新厂商适配或子 Agent 扩能。本地模型间的接续和相应设置、来源展示在独立 PR 阶段完成，K 批次只迁移已验证的行为。

### 目标编译依赖

箭头是左侧编译时依赖右侧，不是运行时调用顺序。只列与内核有关的边，省略通用库及各实现自己的基础设施。

```text
:core:model                          Kotlin/JVM，产品记录与兼容格式
:ai:engine     → :core:model         调用契约、通用循环与工具执行基础
:core:runtime  → :core:model、:ai:engine
:ai            → :ai:engine          具体模型协议、网络、编码和供应商创建
:core:storage  → :core:runtime        实现存储契约
:tools         → :core:runtime        实现受控能力，可使用 engine 的工具类型
:acp           → :core:runtime        实现协议连接、事件和响应
:app           → 内核及具体实现       组装同一个 Runtime，承接 Android 和现有消费者
```

- Runtime 对内保留会话、轮次、上下文、提示词、历史、子任务、审批、恢复与诊断的直接协作。对外只给消费者操作/观察/查询，给实现方必要的接入契约。依赖由外层装配；Runtime 不直接或经别的库绕回 `:app`、具体供应商、存储、工具、ACP、Web 或 Compose。不要为每个类建接口或再拆 API/SPI/Impl。
- Model 不反向依赖引擎；Engine 优先 JVM。Runtime 允许用无 Compose 的 Android Library，不为纯 JVM 改写整套基础设施。平台对象、资源、渠道判断、DI 容器不进入核心决策。旧 UI、媒体、备份等不因本轮统一搬家；只处理跨内核的边。
- **先改依赖，再搬代码。** 例如 K10 先把存储接口及必要值类型放进 Runtime，K13 将具体实现迁到 Storage，K20 再完成会话本体迁移。期间由 `:app` 装配，依赖已理顺的代码可以提前搬。互用 `internal` 的实现一起搬。不要为过渡复制状态、双写、全量改成 `public`、加全局服务定位器或保留两套实现。迁移一次只有一个源码归属。名字和目录可调整，依赖方向不能靠改名达成。

### 怎样判断解耦完成

从实际消费者反查：新入口决定了什么，原来做同一决定的路径是否已退出？把完整设置藏到接口后、保留原对象回指、只换函数名或目录，都没有改变依赖。允许调整内部类型、数据流和调用点；查询、执行前复核可以复用同一规则，不要求共享同一对象。先打通一条真实路径，再按职责迁移其余消费者。

### 保留的行为与数据

- 已加载会话只从 `ConversationSession` 最新 `committed` 变换；展示预览不写回，不当成已确认的数据库修订。真实副作用先校验执行归属、授权与审批，保留同步 `onCheckpoint → StepCheckpointed → session.checkpoint` 屏障；失败不派发，重启不自动补跑。已有索引、引用清理和局部恢复机制继续使用，不另建同步日志。
- **默认不迁移磁盘数据，不冻结运行时结构。** 保留兼容格式，按需在边界转为运行时所需的值。纯搬迁优先不改 Kotlin 包名、序列化名、字段默认值或存储位置。保护全部会话节点、候选与选中关系、附件、工具原件、上下文来源、项目/预设/模型绑定；保护供应商和模型 ID、端点、路径、密钥、账号与刷新凭据、自定义请求配置。未能解析不等于空数据或可改投默认模型。其余设置正常兼容，不为缓存、MCP、记忆等另造迁移工程。确需改变格式或破坏性处理先确认，配置重写前保留原始字节快照。测试只用合成或脱敏样本。
- **兼容也包括读回后的行为。** 部件版本、历史引用、工具执行绑定等派生值即使没有独立数据库字段，也可能随记录保存。改其输入或编码时追到读端：用旧样本区分「语义没变仍有效」和「目标或权限已变必须失效」。临时授权和纯缓存不因此延长寿命。
- **验收样本可替换，目标不能省。** 复用现有回归，缺口补最小行为样本。验证决策时从它的上游进入、在下游看结果，别让替身代替待验证的判断。例如路由看实际目的地，审批看派发次数，恢复看重开后能否正确继续。无需为每个入口复制一套集成测试。测试跟着行为走，涉及多端真实实现的留在集成侧。
- **检查随代码迁移。** 迁移测试时同批更新 `tools/fast-check.sh`、`tools/app-core-tests.txt` 和 `.github/workflows/build-fileapi-debug.yml` 中受影响的任务、过滤与报告；确认新任务实际运行，原有设备/宿主覆盖不丢。改工具按仓库约定跑工具测试。路径变更同步修正 `ArchitectureBoundaryTest`、Gradle 测试输入和导航。特别注意 App 的 `--tests` 过滤不能误套到新模块，CI 的宿主/手机专项不能随文件搬迁漏跑。

## 施工地图

| 里程碑 | 包含批次 | 验收后停在 | 到这里应当成立 |
| --- | --- | --- | --- |
| P1 数据与引擎 | K01–K05 | **K05** | 会话记录与通用循环可脱离具体供应商验证；拆分没有改变协议回放和请求测量 |
| P2 业务入口 | K06–K09 | **K09** | 内核只读所需配置，Android、Web 和诊断按各自权限使用同一套会话语义 |
| P3 存储 | K10–K13 | **K13** | 存储负责落盘，会话负责决策；旧会话、文件引用与供应商绑定可继续使用 |
| P4 逐轮执行 | K14–K17 | **K17** | 同一会话经正常入口完成模拟 A → B → A；具体 ACP 适配的迁移留到 K18 |
| P5 内核独立 | K18–K21 | **K21** | 现有 ACP 和宿主接入完成，内核可独立回归，App 装配可用 |

- **P1 → P2**：K05 → K05.1 → [Provider 阶段](provider-continuation-design.md) → K06。Provider 阶段沿用自己的批次与停点，不重编号 P1～P5。PR03 后先完成 R1.1 并停下复审，之后才是 PR04。
- **接续范围**：「做 K03」只做 K03；「做到 K03」从尚未完成的批次开始，包含 K03。若已完成 K01–K03，「下一批」只做 K04，「下一个里程碑」则做 K04、K05 后停。
- **按批验收，按指定范围停**：依据主线代码和测试判断已完成部分，逐批验证再继续；在终点核对相应结果，不额外设一轮全量验收。若中途停下，说明已验收到哪一批和剩余问题，不能只凭最后一批的测试宣称整个阶段完成。
- **优先最终依赖关系，其次控制单批理解范围，最后节省 Token。** 一批不等于一次提交，一个阶段也不要求同一段上下文做完。可在指定范围内按实际耦合拆合工作，语义分离按调用链切，纯移动可一次多搬；不借机提前实现下一阶段。

## K01 提取消息记录与兼容样本

**本批边界**：先让 `:core:model` 能独立读写一条消息。`Conversation` 及其选择关系留到 K02，供应商配置与循环留到 K03、K04。

**入口**：`:ai` 的 `Message.kt`、`UIMessagePart`、`MessageMetadata`、`ToolExecutionOwner`、`TokenUsage`；App 的 `ConversationNodeReads.kt`、`ContextUnit.kt` 中的 `version`。

建立 `:core:model`，一起移动消息、部件及其实际所需的枚举、元数据和序列化支持。保留签名、服务器工具、审批与委派记录。`UIMessage.snapshotModel()` 构造供应商 `Model` 只为显示，移到使用侧，不把 `Model → ProviderSetting` 拉进来。不要整包搬 `ai/ui`，流合并仍属引擎。注意 AI 的 `json` 与 App 的 `JsonInstant` 空值策略不同。

**验收**：先用改动前的实现固定一个带工具与签名的样本，再读回并核对部件版本。`UIMessagePart.version()` 取决于编码结果，仅新代码自写自读不能证明旧来源有效。参照 `UIMessageSerializationTest`、`ConversationLegacyBaselineTest`。

## K02 提取会话、配置与上下文记录

**本批边界**：在 K01 的消息之上，能独立还原整段会话。数据库读写和会话执行不随模型搬迁。

**入口**：`Conversation`、`MessageNode`、`ConversationConfig`、`ConversationContext`、`SessionWork.kt`、`LocalToolOption`、`AcpConfig`。

只取持久化记录、必要的选项类型/宽容解码器及只依赖自身数据的行为。`files: List<Uri>` 留在平台侧；`bindConfig`、补模型快照、分叉来源裁定和审批决策留在业务侧。保留 `originalConfig` 的原件传递，不靠暴露完整配置或 Service 解决跨模块访问。不要整体搬 `data/model`。

**验收**：旧会话读回仍有全部候选、选择、配置和上下文引用，分叉后只保留有效来源。看 `ConversationConfigTest`、`ConversationForkTest`；Model 单独编译不需要 App、Android 或 AI 实现。

## K03 移出供应商和默认配置中的 UI

**本批边界**：使供应商配置类型脱离 Compose，为 K04 搬迁扫清依赖。全局配置如何提供给 Runtime 留到 K06。

**入口**：`ProviderSetting`、`DefaultProviders`、`RecommendedProviders`、`SettingsNormalization`、`Settings`、`ProviderAccountManager`。

先移出 `ProviderSetting` 两个 `@Transient` 的 Compose 描述回调和 `DefaultProviders` 中的资源、Markdown 渲染，按现有身份在展示侧补描述。主题的持久化值与主题渲染分开。保留供应商类型标识、内置 ID、显式删除及账号更新语义；不要换配置文件或把凭据复制进消息快照。

**验收**：自定义端点及请求设置、模拟账号刷新凭据在读写后仍对应原模型；用户删掉的内置项不复活。看 `SettingsFieldsTest`、`SettingsStoreTest`、`ProviderAccountManagerTest`。

## K04 独立通用执行引擎

**本批边界**：不依赖具体 Provider 实现也能跑通模型循环。协议回放与请求计量留到 K05。

**入口**：`AgentLoop`、`AgentHooks`、`ToolBatchExecutor`、`ApprovalGate`、`Provider`、`Model`、`ProviderSetting`、`StreamChunkHandler`。

建立 `:ai:engine`。把通用请求、工具、流处理、重试/输入拒绝识别和相关值类型一起迁入。`Model.providerOverwrite` 与 `ProviderSetting.models` 互引，K04 搬迁时作为一组处理；这不是执行层的长期契约，Provider 阶段负责解除运行时互引。`ProviderManager`、具体 Provider、HTTP 和媒体编码留在 `:ai`。核对 `:search` 等现有调用方，不通过反向依赖找回旧 `internal`。

**验收**：Engine 用模拟 Provider 跑 `AgentLoopTest`，覆盖一次工具审批续跑或输入拒绝重投；具体协议侧 `ProviderRequestGoldenTest` 保持请求语义。

## K05 让请求测量与协议实现分离

**本批边界**：在 K04 的通用循环与既有供应商之间对齐回放、测量和实际请求。这里结束 P1，不要求 Runtime 已独立编译。

**入口**：`HistoryPayload`、`HistoryTrim`、`RequestSize`、`ProviderCapabilities`、`ModelRegistry`、`PromptCompiler`、`ContextProjection`。

沿实际请求追一次「投影 → 测量 → 发出」。提取能共享的纯回放/计量规则；需要具体编码器、Google 签名来源或实际文件访问的部分，由调用方提供事实或窄操作。注意 `HistoryPayload` 对 `providers.google`、`RequestSize` 对平台 URI 的依赖。不要在 Runtime 复制厂商规则或另算一份估值。

**验收**：同一份带附件或签名工具的历史，换目标后按原规则回放和计量，原文不变；上一步测量的请求就是实际使用的请求。看 `PromptCompilerTest`、`HistoryMaterialsTest`、`AdaptiveContextTest`。

## K05.1 对齐历史计量与实际协议回放

**本批边界**：修正同一份 `StepRequest` 在计量和实际编码时对「哪些内容会发送」的不同判断。前两项在 `63105456` 已离线复现，第三项先验证。沿用 `ReplayTarget` / `MeasurementPayload`，共享必要的协议判断，不让 Engine 依赖具体 Provider 实现，不为估算提前上传、完整编码两次或改写历史。控制面板展示留给 K08。

1. **Responses 账号路径漏算**。对照 `ChatGPTProvider`、`GrokProvider` 和 `ResponseAPI.addAssistantItems/addServerToolItem`，核查 `HistoryPayload.kt` 的 `historyPayloads`、`replayedBy` 及 `HistoryTrim.kt`。按实际协议而非账号类型识别回放。加密推理按实际发送次数计传输字节，不当正文 Token；实际回放的服务端工具不能整块漏掉，裁剪收益沿用同一口径，不放宽保护条件。
2. **Google 跨渠道签名多算**。对照 `GoogleProvider.toGoogleServerToolParts` 与 `RequestSize.kt` 的 `serverCost` 调用。代理切到 Vertex、策略要求剥离外来签名时，服务端工具 `call/result` 中被剥离的 `thoughtSignature` 不计入传输量；原渠道仍回传的签名要计入。保留工具正文和历史原件。
3. **原生上传回退 Inline（已复现并拦截）**。`RequestSize.usesFileData` 按引用估算，但两开关均开启、原生上传失败时实际改发 Base64；两个各 420,000 字节的附件曾以 544 字节通过 1 MB 预算，真实 JSON 为 1,120,491 字节。GenerateContent 和 Interactions 在流式/非流式路径均于模型请求发出前复核附件解析后的同一份整包 JSON；保留正常原生文件引用收益，不在估算阶段上传文件或重复编码。

**验收**：复用 `PromptCompilerTest`、`ChatGPTProviderTest`、`GrokProviderTest`、`GoogleCompatAndThoughtSignatureTest` 的样本或构造器。固定其余内容，每次只把一个字段从 1 个 ASCII 字符放大到 1,100,000 个；对照真实请求 JSON 与 `StepRequest.measure()` 的字节增量和 1 MB 限制下的 `fits`。Responses 两项应随报文增长并超限；Vertex 已剥离的签名不应使小请求超限。确认原件不变，不要求总字节逐一相等。仅断言请求对象相同或跨渠道总量下降不足以覆盖这些问题。完成后停在 K05.1。

## K06 用运行时所需的配置替代全局 Settings

**入口**：`SettingsStore`、`ConversationChoices`、`ConversationOptions`、`LocalExecutionTarget`、`LocalTurnScope`、`DelegationBinding`。

从会话实际读取的预设、模型、项目、搜索和权限字段出发，建立 `:core:runtime` 的首批真实配置契约。沿用 Provider 阶段的有效目标和搜索决策，不从持久化字段重新推导，也不要从模型覆盖或回调把整个供应商目录重新带进内核。完整 `Settings` 留在外部；只让内核看到需要的值，尤其不要通过 `SearchServiceOptions` 把 `:search → :ai` 引回来。沿用一个配置来源，分清「选择变化下轮生效」和「当前请求、重试、派发必须复核」。不要把主题、备份、语音和服务管理器塞进运行时快照。供应商所需敏感配置不进入对话展示状态、诊断输出或工具参数。

**验收**：生成中更换下一轮模型不会改投当前请求；禁用原端点或撤销单项能力后对应操作被阻止。看 `LocalTurnScopeTest`、`ConversationConfigTest`。

## K07 收敛会话入口与状态所有权

**入口**：`ConversationFacade`、`ConversationAction`、`Choice`、`ConversationOptions`、`ChatService`、`ChatVM`、`ConversationInbox`。

以现有 `submit/perform`、观察流和查询为主。将聊天页仍需具体 Service 的子任务、诊断、远端权限等按实际操作收窄；同时处理 `ChatVM` 经仓库和会话服务两边写收藏的路径，别只把构造参数换成接口。保留立即操作返回前占队列/任务槽、审批回执与生成完成的区别。`ConversationAction` 与 `Choice` 等直接子类型一起处理；同一实例提供各入口。消费者观察忙闲、按目标发停止意图，不持有可写 Session 或直接取消运行时的 Job。

**验收**：聊天页不再注入具体 `ChatService`；连发、停止、恢复队列不会因转发增加第二次派发。看 `ConversationInboxTest`、`ChatSendControllerTest`。

## K08 让旧 Android 界面只消费业务结果

**入口**：`ChatControlSheet`、`ContextControls`、`ChatTimeline`、`TimelineProjection`、`ConversationExport`、`ChatMessageTools`、`SubagentCard`。

使用上下文工程已交付的维护预览与确认入口。界面收集选项和用户指定的范围，不自行推算维护选区、判定执行权或拼装协议限制。把 `ContextHistory.display` 等所需的展示语义做成可复用的只读查询或投影；Markdown、分块、滚动和缓存仍归 UI。聊天和导出共享语义，保留增量预览，不逐 token 复制整棵历史。与会话无关的旧页面不翻修。

**验收**：同一段已提交历史在聊天和导出中有一致的工具标记；流式预览不污染原件；切换分支后旧维护确认不能生效。看 `TimelineProjectionTest`、现行手动维护测试。

## K09 拆开 Web、诊断和会话业务

**入口**：`ConversationStream`、`ConversationRoutes`、`DebugRead`、`CrossSessionCoordinator`、`DebugApproval`、`ChatService` 的 Web 异常。

把 HTTP 异常、DTO 和 SSE 编码留在外侧。`DebugRead` 用到的 `webConfig/webOptions` 如有共同语义，只共享已筛选的值，保留各入口各自的授权和脱敏。Web、悬浮窗、语音、调试复用内核动作，不让开放给一个入口的能力自动开放给其他入口。保持 SSE 确认修订与采样预览分开。

**验收**：执行同一允许的操作得到一致结果；观察流重连不把旧预览当提交，不扩大 Web 授权。看 `ConversationStreamTest`、`WebSettingsTest`、`CrossSessionCoordinatorTest`。若涉及 `web-ui`，先读其 `AGENTS.md`。

## K10 划清会话提交与恢复的决策权

**入口**：`ConversationStore`、`ConversationSession.flush/checkpoint`、`DatabaseConversationStore.loadConversation`、`ConversationRepository.commitConversation`。

先就地拆职责，真实的存储契约放入 Runtime。会话负责基于最新值补全配置、判定恢复和确认基线；存储负责读取、写前保护、主事务和提交后维护。保留现有先后关系、并发时对更新字段的保护和主事务成功的唯一确认点。不要把索引/清理成功变成工具继续的条件，也不要把异步排队视为提交。

**验收**：主事务失败时下一工具零次派发；主事务成功而派生维护失败时不重放已提交步骤。看 `ConversationCheckpointPersistenceTest`、`ConversationIndexRecoveryTest`。

## K11 解除存储对活跃会话的反向持有

**入口**：`DatabaseConversationStore` 的 `sessionLookup`、分叉与删除，`ConversationReferenceCleanup`、`ChatDraftManager`、`ConversationHistoryReader`、`ToolOutputStore`。

分叉选源、删除前停止任务、恢复草稿归属由会话侧协调。存储执行复制、读写、清理，只按需询问当前活跃引用或忙碌状态，不持有 SessionManager。覆盖队列、提交中的输入、草稿及分叉复制期间的引用保护。历史可见性由内核先判定，归档实现只提供受限读写；不要让路径成为回读授权。

**验收**：分叉复制或草稿仍引用文件时不早删，最后引用解除后沿旧机制回收；旧工具引用能按范围回读。看 `ConversationReferenceCleanupTest`、`ChatDraftManagerTest`、`ToolOutputStoreTest`。

## K12 搬迁 Room 与既有数据库入口

**入口**：`AppDatabase`、`AppDatabaseFactory`、`SQLiteConfiguration`、`ConversationReferences`、`ConversationDAO`、`app/build.gradle.kts`。

建立 `:core:storage`，搬迁数据库定义、DAO、迁移及必要值类型。先解开 DAO 对 `LightConversationEntity` 所在仓库文件、`ConversationReferences` 对设置定义的反向引用。保留同一个数据库、工厂和备份校验路径。把 KSP、历史 schema、迁移测试资源和 Gradle 输入指向同一份权威目录；不要因换模块重建 schema 或重置旧检查。

**验收**：基线数据库名 `rikka_hub`、版本 40；以开工时实际版本为准。版本与所有既有 schema 内容不因搬迁变化。`ArchitectureBoundaryTest` 基线只冻结 1–39，另核对其后已有文件；保留 `Migration_38_39_Test` 及现有后续迁移链。

## K13 接入配置、仓库和文件存储实现

**入口**：`PreferencesStore.kt`、`SettingsFields.kt`、`SettingsBindings.kt`、`SettingsRecovery`、`ConversationNodeReads.kt` / `ConversationNodeWrites.kt`、`readContext`、`PendingRestore`。

将设置存取、会话仓库、附件与归档实现迁到 `:core:storage`，接上配置读取、会话提交和活跃引用契约。旧配置解码、会话引用核对、草稿与备份启动顺序不变。需要业务裁定的旧上下文绑定仍走原算法，不在仓库重写。保持 `settings` 单实例及 `providers` 等键，`upload`、`conversation_tool_archives`、`chat_drafts` 的位置与寻址不变。若范围大，先配置与恢复，再接节点/归档；不要顺手改备份协议。

**验收**：旧样本读入、正常修改、重开后，候选和来源仍在，模型仍指向原供应商。看 `SettingsRecoveryTest`、`ConversationNodeWritesTest`、`PendingRestoreTest`。需要实机时用一次正常覆盖安装检查旧会话、附件/归档和供应商即可，不要求清数据或逐版本安装。

## K14 分开工具选择、授权与实际执行

**入口**：`ChatToolFactory.options/createTools`、`Tool.boundTo`、`ApprovalGate`、`LocalTurnScope`、`ChildAccess`、`LocalTools`。

内核决定本轮暴露范围、资源绑定与动态复核；实现方提供环境事实、操作要求和实际执行。询问可用性不能启动权限申请。保留同一份实际工具表、单项撤权、执行归属、审批及同步屏障。先用定向回调切断 `LocalTools → Lazy<ChatService>`，不要传完整会话门面替代。会话历史、状态、交接请求和委派的语义仍在内核。

**验收**：沿用 R1.1 的旧待审批样本，原目标重开后经用户批准只派发一次；资源或授权发生变化时旧决定不能执行。远端同名工具不进入本地执行器。看 `AgentLoopTest`、`TurnEngineTest`、`SubagentRuntimeTest`。

## K15 提取具体工具能力

**入口**：`WorkspaceTools`、`BackgroundShellManager`、`McpManager`、`LocalTools`、`DelegationBinding.childFiles`。

建立工具实现模块（`:tools` 为逻辑名，源码目录与已有 `tools/` 开发脚本分开）。先用工作区读写和后台任务接通真实契约，再按搜索与 MCP、设备操作等独立调用链分批搬迁，不必一次读完所有工具。文件、命令、搜索、MCP、设备和诊断实现只取需要的服务；系统组件和渠道限制在宿主侧装配。用工作区事实和受限操作替代把 `WorkspaceEntity`、整个设置或 DAO 交给 Runtime。主任务和只读子任务不能因共用实现而获得相同授权。

**验收**：同一路径在主会话和受限子任务中遵守各自边界，停止目标正确。看 `WorkspaceFileToolsTest`、`SubagentSourceTest`、`PhoneUseToolTest`，保留 CI 的宿主环境专测。

## K16 让客户端驱动的模型循环脱离具体宿主

**入口**：`ChatRequestFactory`、`PromptCompiler`、`TurnAttachments`、`SessionContext`、`UsageRecorder`、`SubagentRuntime`、`LocalModelBackendAdapter`。

沿本轮准备和 `prepareStep` 收拢提示词、上下文、工具与子任务编排。注入选定的模型调用、媒体转换、环境读取、用量落盘等真实外部能力；不把 ProviderManager、Android PDF 渲染或 Usage DAO 搬入内核。不改上下文算法、预算或工具循环。保留单收集器，逐工具确认不等于整批执行完成，下一步维护不另起生成。

**验收**：一次多工具回复经历交接后仍在同一轮继续；独立子任务沿用自己的授权、预算和证据范围。看 `AgentCompactionTest`、`TurnEngineTest`、`UsageRecorderTest` 及开工时的子任务预算回归。

## K17 会话持续存在，逐轮绑定执行目标

**入口**：`ConversationTurnCoordinator.sendQueuedMessage/runTurn`、`PreparedTurn`、`TurnBackend`、`TurnEngine`、`AcpTurnHost.send`。

从已有两条路径提取本轮准备、执行、确认或失效的最小协作。保留 PR 阶段本地模型接手同一回复的执行段与回归，不把它当作下方跨后端模拟的替代。会话拥有排队、历史可见性和提交权；协议只能消费允许的输入、报告事件和续接结果。不能只抽 `run()` 而漏掉连接前和终态后的处理，也不能强迫两条路径在同一时点追加用户消息。能力查询和实际派发依据同一选择，执行时再校验。不要新增会话种类或强制每个协议实现模型推理接口。

**验收**：通过正常的选择和发送入口，模拟 A（客户端循环）→ B（协议端维护续接状态）→ A，使用同一会话和真实 Session/Turn 逻辑。B 只拿允许的输入，回到 A 后，B 的可见回复可参与下一轮，远端工具记录不会变成本地待执行调用，失效的续接或旧审批不可复用。在测试里直接轮换三个 `TurnBackend.run()` 不算通过；这里也不承诺真实 ACP 已能交接。

## K18 分离现有 ACP 适配

**入口**：`AcpSessionTransport`、`AcpConnection`、`AcpBackend`、`AcpMirror`、`AcpPermission`、`AcpSessionBinding`。

把连接、协议帧、远端工具镜像和权限响应移到 `:acp`。工作区启动由宿主提供，协议侧拿不到可写 Session。`TurnEvent` 不反向引用具体连接或权限处理器。启动前先落盘使旧绑定失效，加载失败保留原件，同意授权前经过同步屏障，仅在匹配的完整终态已确认后重绑。停止或断连不重放，历史回放不二次插入。同步迁移旧适配器源码边界检查。

**验收**：`AcpTurnHostTest`、`AcpBackendTest` 的既有协议样本能区分首次发送、正常续聊与断连失效；停止后旧卡片不能再授权。不需要真实 CLI 才能验证本批。

## K19 剥离 Android 运行环境和装配

**入口**：`ChatService.launchGenerationJob`、`PostTurnCoordinator`、`AppModule`、`ChatGenerationForegroundService`、`ChatNotificationManager`、`CrossSessionCoordinator`。

前台保活、通知、应用作用域来源、资源文案、渠道与系统服务归宿主；会话引用、任务归属、取消和后处理时序归内核。App 注入实现，不把 Koin 或 Application 变成全局入口。核对语音、悬浮窗、Web、后台任务和启动恢复仍连接同一实例。此时应能明确列出待搬文件，剩余问题若仍是业务决策就先解决，不留给机械迁移。

**验收**：切离聊天页不误停后台生成，停止只影响对应任务，后处理只执行一次。看 `ConversationSessionManagerTest`、`PostTurnCoordinatorTest`、`ChatFloatingTrackerTest`。

## K20 迁入 Runtime 本体与独立回归

**入口**：`ConversationSessionManager`、`TurnEngine`、`SessionContext`、`ChatService` 剩余业务部分、`FakeConversationStore`、`TurnEngineTest`。

按前面形成的边界成组搬迁内部实现，保持既有入口，不再改变行为。将 `TurnEngineTest` 中依赖 Web DTO、ACP 协议适配、Shell、Room 用量记录的组合场景留在对应集成侧；内核用窄替身驱动真实状态机，不以 `testImplementation(:app)`、共享源码目录或扩大生产可见性解决测试依赖。

**验收**：只请求 Runtime 的实际单测任务，确认不编译 `:app` 也能跑发送、预览、同步提交、失败恢复及 K17 的切换场景；再由正常 App 检查验证装配。只看任务计划不算跑过。

## K21 收口并结束本轮

**入口**：`settings.gradle.kts`、各模块依赖、`tools/fast-check.sh`、`tools/app-core-tests.txt`、CI 工作流。

从生产依赖和实际测试结果反查：删掉临时转发、重复配置映射与不必要的公开入口，核对新模块任务、过滤、测试资源、CI 报告与代码导航。更新[生成链路](references/chat-generation-pipeline.md)及受影响的现行说明。不要为了目录美观再批量改名。

**完成标准**：内核独立回归与 App 集成都成立；已有会话、供应商和现行上下文行为保持；协议或平台实现不能绕开内核另写会话；换掉聊天页面不需要重做执行决策。旧 UI 仍在 `:app`、Runtime 仍是 Android Library 都不阻塞结束。本地模型与真实 ACP 之间的历史交接、进一步子 Agent 能力和 UI 重写另行设计。
