# 产品内核独立化：施工路线

**交付目标**：无需编译 `:app`、启动 Android 应用或连接真实供应商，即可验证会话从操作到执行、提交、恢复的主链。现有客户端仍能使用；换掉聊天界面不必重写业务决策。不要求清空 `:app`、建设通用 SDK，或在本轮交付[独立服务器、跨实例复制与活动入口](product.md#6-平台定位与可迁移性)。

按 `rg -n '^## ' docs/core-decoupling-design.md` 定位「施工地图」「共同约定」和当前批次。入口是定位线索，不限定实现。按开工时的主线、实际消费者和测试接手，不回退到文中提交。长期边界见[整体架构](architecture.md)，现行行为见[会话](mechanisms/conversation.md)、[执行](mechanisms/execution.md)和[上下文](mechanisms/context.md)。

## 施工地图

| 阶段 | 顺序 | 结果与停点 |
| --- | --- | --- |
| P1 数据与引擎及后续修复（已完成） | K01–K05 → K05.1 | 记录与通用循环独立，回放和计量对齐 |
| [多渠道模型执行与接手](mechanisms/provider.md)（已整体验收） | R1–R4 | 客户端驱动的模型可跨渠道接手同一回复。 |
| P2 会话独立化（K06 已整体验收） | [K06A](#k06a-固定会话配置基线与旧数据兼容) → [K06B](#k06b-让实际执行脱离原预设与完整-settings) → [K06C](#k06c-应用预设与会话提示词编辑) → [K06D](#k06d-空间回归文件夹) | 会话持有配置，执行不依赖原预设；应用预设与文件夹归类各自独立。 |
| P2 [主会话计量](context-management-design.md#施工地图) | C01 已实施 | **C01**：核对[计量修正和离线基线](context-management-design.md#c01-让实际请求和空闲预览有可替换的计量入口)。独立验收通过后先转 H01，不直跳 C02。 |
| P2 [消息 v2 专项](message-history-design.md#施工地图) | H01–H05 已整体验收，维护者确认真机升级成功、历史检查正常 | **H02** 审执行、[执行中补充](message-history-design.md#执行中补充)、提交与恢复；**H03** 单独核对原件投影、回读与 C01 对照；**H04** 审补充入口、各投影及旧写路径退出，**H05** 验收旧数据导入与整体行为。通过后回 C02。 |
| P2 [主会话上下文专项](context-management-design.md#施工地图) | C02–C03.1 已验收；C04–C07 已实施，联审返工已提交。[C07.1B 离线筛选](context-management-design.md#c071b-候选策略与离线筛选)已完成，[B1 计量修正](context-management-design.md#c071b1-校准与前缀判断)已实施，[B2 补充对照](context-management-design.md#c071b2-信息与低压力整理对照)已完成。[C 模拟评测链路](context-management-design.md#c071c-最小评测链路与任务)已验证，[C1 保护范围修正](context-management-design.md#c071c1-比较与通读的保护范围)返工已离线验证，停在 C1 待验收。D 须另行授权；策略收敛并通过联审后接 C08–C10 | **C03** 审行为等价与决策独立；[C03.1](context-management-design.md#c031-历史操作的协议边界与表示转化) 单验工具精简；[C07.1](context-management-design.md#c071-自动管理策略对照与收敛) 在 A、B2、D 后看结果，**E 后合并独立复审** C07 返工（含 C05.1）与最终策略。**C09** 审正文损失和权限，**C10** 整体审阅后回 K07。 |
| P2 业务入口 | K07 → [K07.1 普通排队持久化](#k071-普通排队输入的可靠保存与恢复) → K08 → K09 | **K09**：Android、Web、诊断按各自权限消费同一业务规则 |
| P2 [会话协作专项](session-collaboration-design.md#施工地图) | D01–D05 | **K09 验收后、K10 前**。**D02** 审授权与提交，**D04** 审回报、撤权和竞态，**D05** 整体验收后回 K10。 |
| P3 存储 | K10–K13 | **K13**：会话决定、存储落盘；设置来源可以替换 |
| P4 逐轮执行 | K14–K17 | **K17**：一个会话经正常入口模拟客户端循环 → 原生智能体 → 客户端循环 |
| P5 内核独立 | K18–K21 | **K21**：独立回归和宿主装配都成立，交整体审阅 |

- **施工停点。** 「下一批」只做一批；「下一个里程碑」取所在专项或主线的下一个停点。「做到 K07」不含 K07.1；随后先做 K07.1，再到 K08。已提交或 CI 通过不等于已独立审阅。接续核对上次验收结论和其后的修复；除表中明确后移的复审外，缺结论先补审，不重做已实施批次。专项验收后回到表中下一段，不自动取得施工授权。
- **C 系列单独授权。** K06 到 D 为止；做完不自动开 C01。专项在 Runtime 收拢主会话的上下文决策，K 系列只迁移届时已验收的行为。后续批次按[专项施工地图](context-management-design.md#施工地图)辨认停点，不另排一套上下文进度。C07 返工未判通过，合到 C07.1E 独立联审；策略评测的真实调用逐批另行授权，不由施工许可推导。
- **H 系列单独授权。** 即使要求「做到 C03」，也不自动跨过 C01 验收或开 H。H 直接改变历史原件、读写与关联方式，只有[本次旧数据导入](message-history-design.md#旧数据的一次性取舍)按已确认范围降低旧执行现场兼容要求。后续 K/C/D 的「同一回复」指用户操作和续接的范围，不要求完整回复是一个持久化对象。H05 不自动开 C02。
- **D 系列单独授权。** K09 不自动开 D01，D05 不自动开 K10。按专项停点审阅，K10 起可另行授权试用。K10–K13 迁移时保留委派接收与结果去重的提交保证、分叉不转授权和重启不重放。K14 后按[试用证据复查](session-collaboration-design.md#k14-后复查)，不自动扩大范围或推迟 K15。
- **工程施工串行。** K、C、H、D 各批按表推进，不要求用户协调多条施工线。仅 [K15](#k15-提取具体工具能力) 可由设计会话按下述条件试点并行；不影响产品内部原有的并行工具行为。
- 按最终依赖安排工作，再控制单次理解范围，最后节省 Token。批次不等于提交数或会话数。同一批可按真实调用链分段。只汇报本次范围、验证、未验风险及停点，不额外制作交接报告。
- [M10 子 Agent 上下文](todo-subagent-context.md)留到本轮之后。长期记忆重构、真实 ACP 历史交接与精确分叉、前端重写和桌面端另议。不要自行扩大范围。

## 共同约定

- **先改依赖，再搬代码。** 按[目标编译方向](architecture.md#3-逻辑协作与编译依赖)由外层装配。契约有真实消费者后，依赖已清的实现可提前迁移，互用 `internal` 的实现一起搬。不要用全量公开、双写、全局定位器、完整对象回指或共享源码目录掩盖旧依赖。Runtime 可用无 Compose 的 Android Library。
- **默认值按用途区分。** 新建初值、旧记录缺项时的兼容值、用户显式重置和损坏保护不必相同。每项业务规则由负责它的模块定义，调用方不另猜。更换新装供应商目录属于[开箱体验专项](todo-initial-configuration.md)，不随 K 系列迁移实施。
- **保留运行语义。** K06 改变预设与文件夹行为，K07.1 增加普通队列的重启保留；纯迁移不借机改算法。已加载会话只变换最新 `committed`，预览只展示。保留调用归属、授权、审批和 `onCheckpoint → StepCheckpointed → session.checkpoint` 同步屏障。失败不派发，中断不自动重放。
- **保护原件。** 纯搬迁不改序列化名、默认值、存储位置和既有 schema。配置迁移或重写前保留原始字节快照；破坏性取舍先确认。保护会话节点、候选、工作笔记、证据、附件与归档，以及模型和渠道身份、端点、密钥、账号凭据和自定义配置。损坏不等于空配置。检查读回后的引用、权限绑定和实际行为，不只检查能否解码。
- **先看下游结果。** 复用合成或脱敏样本，测试入口可换，行为目标不能省。旧测试若与本批明确目标冲突，核实原因后更新。沿实际使用链核对原决策点是否退出，不用每端复制整套测试。里程碑审阅时用一个真实消费者说明本批移除了什么依赖，还有哪项业务决定仍依赖 App；归回负责的批次解决，不能把业务重构留到 K20 搬文件时再做。
- **分清哪些检查真的跑了。** [本地检查](../tools/FAST_CHECK.md#本地何时跑)按本批风险选择。`pre-push --wide` 含导航、App 短回归、设备测试编译和资产合并，不运行设备测试；常规 CI 跑 App 核心组。按[业务验收选择](../tools/FAST_CHECK.md#业务验收选择)区分本批风险与里程碑累计影响：不是每个停点都要全跑，涉及会话执行与历史存储的跨组件重构收官时，同一最终候选须有常规 CI 及 `room`、`smoke`、`originals` 三组结果。手动 `compose` 只验指定界面样本。设备场景未跑就标未验，不能凭单测、编译或其他组通过替代。H 的隔离与真机切换见[专项交付边界](message-history-design.md#施工地图)。
- **沿业务场景复验，不按模块堆 UI 用例。** H02 核对中断正文、提交前零派发和未知结果不重放；[H04](message-history-design.md#h04-从实际消费者撤下聚合回复的写入职责) 从页面走通隔离 v2 生成、补充、落库与冷启动续聊；[H05](message-history-design.md#h05-一次性导入切换与整体验收) 用冻结的旧库和备份单独做设备迁移与恢复演练。C 系列以 C01 同负载对照实际请求和计量。K07 复验连发、停止与恢复，K07.1 还要在队列未发完时重启，核对保持暂停、手动恢复和只交接一次。具体通过条件仍以各批验收段为准。
- **用后续施工复查上下文。** C10 后，遇到连续超出偏好、资料反复移出又恢复、交接后丢失条件等疑点，若已有[研发记录](context-management-design.md#c051-上下文策略研发记录)并获准读取，先定位当时的决定与实际结果，再提炼脱敏反例。不默认开启采集、授权或额外调用模型，不增施工停点。
- **检查随实现迁移。** 按 [AGENTS.md](../AGENTS.md) 和[检查与交付](../tools/FAST_CHECK.md)执行。模块和测试归属变化时，同批核对 `tools/fast-check.sh`、`tools/pre-push.py`、本地与 CI 测试清单、CI 工作流的任务、过滤与报告、Gradle 输入、边界检查及导航。新模块不能误用 App 过滤，保留设备与宿主专项覆盖。改工具按约定跑工具测试。

## 已完成批次留下的约束

- **K01–K02**：`:core:model` 负责消息、会话、分支、配置和上下文记录。序列化变化不能悄悄使旧部件版本、历史引用或分叉失效，保留损坏配置的 `originalConfig`。修改时用旧样本读回。H 后按导入约定检查旧资料；对 v2 生成的记录完整验证引用、审批与中断恢复。
- **K03–K04**：供应商配置不依赖 Compose。通用循环、流处理、工具与审批在 `:ai:engine`，具体 Provider、HTTP 和媒体编码在 `:ai`。保留既有连接和模型的身份、账号归属与显式删除语义，不要求永久预装原目录。
- **K05、K05.1**：协议回放和计量使用同一判断。Responses 账号路径不能漏算，剥离的 Google 签名不能多算，上传回退内联后仍复核整包上限。固定其余输入，只放大一个字段，对照实际请求与估算增量；估算不提前上传。保留 `ProtocolReplayBudgetTest` 等回归。
- **Provider**：沿用[已落地的生成链路](references/chat-generation-pipeline.md)。配置迁移不能把模型独立连接换回父渠道、把客户端模拟写进预设，或按下轮选择重绑旧审批。保留 `TurnEngineTest` 的 A → B → 重开 → A 和历史节点重新生成样本：同一回复、按目标回放、旧操作不重派、输入不越过当前候选。迁移阶段还要核对来源与末次用量，不能从当前模型反推。

## K06 会话独立化与 Runtime 配置契约

**A–D 已整体验收。** 以下保留施工时的场景和回归要求，现行语义见[会话与配置](mechanisms/conversation.md)和[执行与恢复](mechanisms/execution.md)。这里的旧库是 K06 前样本；H05 另按[消息 v2 导入边界](message-history-design.md#旧数据的一次性取舍)验证，不要求从导入前断点继续。

**先让会话拥有它的配置，再让真实执行消费它。** 不在 `:app` 先建一套临时配置系统，再搬到 Runtime 重做。A 解决记录和兼容，B 解决读取与执行，C、D 接通用户操作。以下是定位线索。涉及审批和断点时，从 `Conversation.replyNode`、`ReplyClaim` 和 `ResumeTarget` 核对实际调用方，不能假定执行对象总在分支末尾。

## K06A 固定会话配置基线与旧数据兼容

**入口**：`ConversationConfig`、`PresetDefaults`、`Overrides`、`Settings.newConversation`、`bindConfig`、`DatabaseConversationStore.loadConversation/prepareWrite`、`SettingsStore.update`、`ChatDraftManager`、`PendingRestore`。

- 从新建草稿开始确定普通配置，随已有保留机制保存，不为仅打开的空白页建库记录。范围包括必要的角色信息、原始提示词模板、温度、Top P、输出上限、流式与时间提醒偏好、模型及工具选择。开场消息只应用一次。保留手动覆盖的来源，值碰巧等于默认不等于取消覆盖。日期、当前模型等动态变量留到执行时展开。分叉保留适用配置，不复制敏感授权。
- **新建选模与旧数据补齐分开。** 新草稿优先采用本次明确选择，否则预选该预设最近一次新对话首次发送所用的模型，按实际渠道和模型身份区分，不按名称匹配。选定后归草稿自己；重开、分叉和旧配置补齐不重新套用最近选择。保留旧 `Assistant.chatModelId` 对历史记录的兼容含义，不把它当作新预设的固定模型，也不把旧会话最后用的模型误认成首发记录。
- 模板 ID 可作来源和展示线索。会话只引用模型、服务和工作区，不复制整个 `Assistant`、模型目录或凭据。不要让新增字段经 Web、诊断、工具或导出意外暴露。
- **自定义请求头和请求体没有天然的敏感性标记。** 核对聊天和压缩两条请求路径，区分普通偏好与需由获准连接提供的敏感配置。不能默认全部可复制、静默丢弃或继续依赖原预设。无法可靠迁移且会改变请求行为时，保留原件，提出迁移方案并先确认；缺必要资源时明确提示，不改投。
- **先保全，再允许模板变化。** 对旧库保留升级时仍可取得的配置，不承诺还原从未保存过的创建时值。可一次补齐或先固定必要的兼容材料再渐进读回；覆盖备份恢复入口。不能等首次打开旧会话才读取可能已被改删的模板，也不要每次编辑模板都扫描全库。补齐不能覆盖更新的会话或重复插入初始消息。模板已丢失且无法可靠还原时保留历史，说明缺项并允许补齐，不猜测其他角色。
- **不能用 `defaults != null` 判断独立化已完成。** 施工前的正常记录已有 `PresetDefaults`，却仍缺角色提示词等运行参数；损坏记录也可能有空基线。未绑定的按可靠来源补齐，部分绑定的只补缺项，已独立的不再套模板；损坏的保留原件及受限状态，不自动改选模型或恢复权限。
- **区分提示词已保存与已生效。** 旧 `customSystemPrompt` 可能被 `allowConversationSystemPrompt` 屏蔽。保留原文本和升级前生效语义，不能解除开关时自动激活旧内容。核对整条保存和 `updateConversationConfig`、`updateCustomSystemPrompt` 等分列写入与确认范围。
- 切换预设与「重新应用默认工具」即使共用合并逻辑，也要区分更新范围。前者同步更新适用基线，后者只更新工具相关配置，不重置角色提示词或普通生成参数。

**验收**：至少有一份用施工前版本生成的、已有 `defaults` 的脱敏样本。取同一预设的两个旧会话和一份已保留的未发送草稿，升级后先修改或删除模板，再首次打开并重开。核对原基线、手动与被屏蔽的提示词差异、附件和模型归属；再跑一次补齐不改已独立的值。另验损坏记录可查看但不自动获得执行能力。此处验记录，实际发包在 B 验证。参考 `ConversationConfigTest`、`SystemPromptVariablesTest`、`SettingsRecoveryTest`、`ChatDraftManagerTest`。

## K06B 让实际执行脱离原预设与完整 Settings

**入口**：`ConversationOptions`、`LocalExecutionTarget`、`LocalTurnScope`、`ChatRequestFactory`、`DelegationBinding`、`DebugApproval`、`CrossSessionCoordinator`。从能力查询追到正常发送、继续、压缩和委派。

- 建立 `:core:runtime` 首批真实配置契约。读取会话自身的普通参数与选择，复用 Provider 的实际目标、能力、搜索和回放判断。完整 `Settings` 留外部，不经模型覆盖、回调或 `SearchServiceOptions → :search → :ai` 引回。不能拼回完整虚拟助手来维持旧依赖。客户端模型目标不等于所有未来执行目标都要满足的契约。
- 配置和必要资源齐全时，原预设不存在不阻断执行。核对 Android、Web、诊断、后台路径的可用性判断，别只删发送前的一处检查。普通消息开轮时取模型，不新建逐条队列配置；下轮选择不改投本轮。重试和派发前复核原目标、授权、资源与明确的搜索撤权。核对新配置对旧审批和计量前缀的影响，不能为兼容直接换绑旧调用。
- **只在新对话首次发送时更新新建偏好。** 沿 `ConversationTurnCoordinator.sendQueuedMessage` 追到首轮实际绑定的模型，按当时的预设分别记住，不回写预设定义或全局模型。打开草稿、试选模型、仅添加消息、运行时通知和辅助请求都不算首发。后续换模、重答和继续不更新；不能等回复结束再从当前选择反推。该偏好不参与已有会话的运行与恢复。
- **设置校验也要区分来源与依赖。** 从 A 的旧库和备份入口追到 `SettingsBindings.kt` 的 `IsolatedServices.checkBindings`、`SettingsRecovery` 和 `PendingRestore`。已独立会话保留的来源 ID 不要求仍有对应模板；未补齐的旧记录、标识冲突和必要资源不可确认时，仍要保留原有保护，不能直接删掉整段校验。
- **别漏掉空闲维护。** 对照 `SessionContext.kt` 中 `manualPlan`、`LocalExecutionTarget?.replayParams`、`trimHistory` 的本地路径，以及交接和单条摘要走的 `compressionContext` / `dispatchCompression`。都按会话有效参数、独立连接和协议选择取值，不再从原预设拼请求头。批量预览不调用模型也不取得派发权，确认后仍须复核绑定；单条「生成摘要预览」本身是模型调用。这里只解决输入来源，不调整选材和预算策略。
- **普通执行不依赖记忆。** 分开预设来源、记忆访问、跨会话原文检索。用户级偏好不属于模板，也不因此全局开启或合并旧库。范围无法确认时不借用其他预设或全局记忆；旧独立库保留原件。既有执行若已使用被撤权的材料，不得继续发送该材料。
- **共享记忆不等于共享原文。** 对照 `MemoryConsolidationScheduler` 的选材与 `MemoryConsolidator` 交给 `createMemoryConversationTools` 的查询范围。整理输入、搜索和回读都限于此次获准的材料，不能仅因同库而扩大。普通聊天的历史检索也不随之开启。只收紧这条边界，不设计记忆分类、写入和召回体系。

**验收与审阅**：用 A 的样本检查实际组装的请求。原模板删除后仍能生成、继续、压缩和使用获准委派。对照批量预览、确认后真正发出的无工具摘要及单条摘要：同一有效目标不改投，预览后切换目标须重新确认。确认显式撤权能阻断对应操作、同库未获准原文不可检索。独立审阅重点是还有哪些路径直接读取模板决定能否执行。参考 `LocalTurnScopeTest`、`ConversationConfigTest`、`SubagentRuntimeTest`。

另用合成样本验证启动与备份恢复：删除来源预设，保留有效的当前预设，再令另一未选用的预设损坏。能安全隔离损坏项时，不因已独立会话的来源 ID 而拒绝；仍依赖缺失模板的旧记录不得静默改绑。参考 `SettingsRecoveryTest`。

## K06C 应用预设与会话提示词编辑

**入口**：`ConversationChoices`、`PresetPreview`、`rebind`、`ConversationAction.ApplyPreset`、`ConversationMetadataController`、`ConversationSystemPromptCard`。

移除预设编辑中的固定聊天模型选择。核对 `AssistantBasicPage`、`HomeAssistantsTab` 和 Web `useCurrentModel`，新建入口使用同一选择规则。尚无首发记录与原模型已不可用是两种情况；后者须明确提示，不静默改投同名模型或其他渠道。

切换是有限更新，不是新建。不读取目标预设的首发偏好来切换当前模型。复用 A 的基线与 B 的生效规则，预览与确认使用同一合并结果，保留忙碌限制与过期检查。保留历史、文件夹、模型、推理、工作区、目录、上下文策略及普通手动覆盖。未手调的适用默认项采用新模板，不重插开场消息。不转授宿主能力、旧审批、ACP 绑定或跨会话数据权限。

手动修改过且在用的系统提示词保留并继续生效，预览明确说明会保留；未覆盖则采用新模板。会话可独立编辑或清除覆盖，不受旧模板开关持续限制；被屏蔽的旧文本须经用户选择才启用。只补必要操作，不为每个持久化字段新增控件。

**验收**：两条会话切到相同的新模板，分别观察有、无手动提示词时的预览和下一次请求。会话或预设变更后旧确认失效，新模板不自动开启敏感能力。仅重新应用默认工具时，核对工具确实更新，提示词与生成参数不变。参考 `ConversationConfigTest`、`SystemPromptVariablesTest`。

新建选模验收：预设甲首发用 A，生成中改选 B；预设乙首发用 C。重启后分别新建应预选 A、C，甲的旧会话仍选 B。甲的新草稿试选 D 后放弃不影响下次；真正用 D 首发后，只有甲的新建偏好变成 D。

搜索预览区分关闭、外部搜索和模型内置搜索；所选方式不可用时说明原因，不把 `config.web` 当总开关。用支持内置搜索、没有手动搜索覆盖的会话预览切换，再只改该模型的搜索默认值，使合并结果发生变化。旧确认必须失效；重新预览并确认后，核对最终的内置声明或外部工具注册与预览一致。

## K06D 空间回归文件夹

**入口**：`Project.kt`、`ProjectControls`、`ProjectRepository`、`ConversationMetadataController`、`FolderRoutes`、Web 文件夹 DTO 与调用方。

文件夹只负责新建位置、归类、筛选和排序。新建按用户显式预设（含侧栏选择），否则按最近使用的预设。移除空间默认预设、工作区及补充指令的配置入口和实际决策；移动不重绑，分叉默认留在原文件夹，删除文件夹保留会话。旧库字段可保留用于兼容，不为改名重建表。

保留旧会话已取得的工作区和补充指令，后者归会话，可查看、修改、清除。旧空间配置保留原件，不因移除入口清空数据。工作区的主要目录、主动加载内容与读写权限是不同问题；未来如需细分范围另议，不由文件夹承担。

**验收与审阅**：带旧默认配置的文件夹中新建不再继承旧项；移入、移出、删除后，原会话的指令、工作区与授权不随归类变化。核对 Android 与 Web 实际入口，更新[会话机制说明](mechanisms/conversation.md)。看 `ConversationProjectTest`、`ProjectRoutesTest`。到此复核 A–D 的完整体验，不只看文件夹页面。

## K07 收敛会话入口与状态所有权

**入口**：`ConversationFacade`、`ConversationAction`、`Choice`、`ConversationOptions`、`ChatService`、`ChatVM`、`ConversationInbox`。

以现有 `submit/perform`、观察流和查询为主。将聊天页仍需具体 Service 的子任务、诊断、远端权限等按实际操作收窄；同时处理 `ChatVM` 经仓库和会话服务两边写收藏的路径，别只把构造参数换成接口。保留立即操作返回前占队列/任务槽、审批回执与生成完成的区别。`ConversationAction` 与 `Choice` 等直接子类型一起处理；同一实例提供各入口。消费者观察忙闲、按目标发停止意图，不持有可写 Session 或直接取消运行时的 Job。以实际业务状态替代对外暴露的任务句柄，区分下一轮选择、本轮执行及历史来源。订阅与取消订阅只管理观察关系，不接管主执行。界面、委派和宿主对特定执行发出的延迟停止请求，须在取消时核对实际执行身份；不把用户明确要求的整会话停止当作旧执行的取消接口。

[会话归档](mechanisms/conversation.md#会话归档只影响目录)按目录操作保留：归档与恢复不替换活跃会话。迁移 `ConversationFacade` 时保留永久删除前的归档状态复核及与恢复的互斥，复核通过才进入 K11 的删除流程。

沿用 H 的[输入归属](architecture.md#会话输入的归属)。排队、补充、停止和恢复队列分别表达意图，收件箱由会话持有。用 A 生成中切换下轮选择到 B 验证：补充只交给仍匹配的 A，普通排队到开轮才选目标；旧页面不能把补充送给后继执行。

上下文沿用专项已验证的操作、范围和呈现结果；本批收拢消费者访问方式，不再让页面或诊断从设置和历史重建维护计划。跨端可改的同一业务参数共用有效范围和合并规则，入口只额外处理格式和各自权限。以 `ConversationAction.Policy` 为例，省略字段保留当前值，不拿构造默认值覆盖。

**生成参数先以推理强度走通。** 沿 `LocalExecutionTarget`、`ProviderCapabilities`、`ConversationOptions` 与 `LocalTurnBinding.params`，分开[会话选择、目标能力和本次请求](mechanisms/provider-rationale.md#为什么换模型保留会话的推理选择)。Runtime 取实际连接、有效协议和本次选择；适配器提供协议限制和映射，能力查询与发送共用同一判断。覆盖独立连接、客户端兼容模式和允许的自定义字段合并。界面不拼报文，Runtime 不依赖具体 Provider 实现。查询不发模型请求。

保留 ChatGPT、Grok 账号目录已返回的档位，不能只剩「支持推理」一个布尔值。未知与明确不支持分开；缺少目录信息时保留兼容路径，不按同名模型猜测或改写用户选择。`ModelsDevCatalog` 精确档位补全和更多厂商适配可独立增强，不作为本批前置，不建通用表单框架。对照同名不同渠道、仅开关、按预算、无档位声明和自定义覆盖，从真实会话入口比对查询结果与最终模拟出站参数，含字段被省略或保留字段阻止覆盖的情况。

按[失败事实与恢复决定](architecture.md#失败事实与恢复决定设计目标)检查 `ConversationFacade.errors`、`ChatError` 和 `TurnOutcome`。把某次请求失败、整轮终止和可继续工作的提示分开；能否继续取决于最新的候选与执行现场，不由异常文案或错误卡决定。无需把全应用异常统一成一种类型。

**验收**：聊天页不再注入具体 `ChatService`。模拟旧观察者离开、新观察者接手，能取回当前进度、队列和待决操作，不凭事件重放再次发送。连发、停止、恢复队列不重复派发。看 `ConversationInboxTest`、`ChatSendControllerTest`、`ConversationSessionManagerTest`。

## K07.1 普通排队输入的可靠保存与恢复

**入口**：从 `ConversationInbox`、`ChatService.dispatchInbox`、`ConversationTurnCoordinator.sendQueuedMessage` 和 `ConversationSession.commitQueuedMessage` 追到会话主事务、附件引用与 `MessageQueuePanel`。K07 先收拢操作与状态所有权，本批在这条真实路径上接通持久化，再由 K08–K09 验证各入口。K10–K13 搬迁存储时沿用本批的提交保证。

- **保留用户已提交的普通输入。** 入队、编辑确认、删除按稳定身份可靠保存，保存失败不报成功、不吞输入。保持原顺序、文字、附件和是否需要回答；草稿不入队，队列不提前进模型历史。编辑不改变位置，编辑队首时后项不能越过。开轮仍按届时有效的会话选择取模型，不为每条输入冻结一份配置。
- **从队列到历史只交接一次。** 取出队首只代表准备提交。把用户输入写入 v2 历史和移除对应队列项放在同一次可靠提交中；失败不派发，成功后不因索引失败或回执丢失重新入队。不按正文、时间或气泡位置去重。附件从排队到提交中、再到历史均有引用保护；撤回、编辑和删除不得误删其他引用。必要的存储演进在本批验证。
- **恢复内容，不恢复执行。** 执行进程重启后在原会话恢复未提交到历史的队列，保持暂停，用户主动恢复才发送。编辑中断恢复最后确认的内容，不恢复编辑占位。切页、重连仍在运行的会话不触发暂停；恢复队列与继续被中断的回答互不代替。只恢复普通用户排队项，不把后台通知、代发、委派或执行中补充转成普通消息，不建通用任务恢复系统。
- **核对两条接收路径。** 本地普通输入走 `commitQueuedMessage`；ACP 现有 `AcpTurnHost.send` 首发可在握手前写入，续聊可在握手成功后才写入。分别对准真正的输入提交点移除队首，不强迫同一时机。模拟握手失败：尚未提交的保留一份待处理项，已提交的不得再入队；旧绑定失效仍须先落盘。不向 ACP 添加执行中补充。
- **保留来源。** 核对 `QueuedMessage.reply`、`debugRequestId` 和 `QueuedNotice`：不持久化协程回执或临时授权，不按字段为空推断用户身份。诊断编辑过的队列内容不能因重启升级成本人确认。分叉不复制待发工作，永久删除后旧回调不能复建队列。

**验收**：队列里放两条同文不同身份的输入，含附件和仅添加不回复的选择。分别在取出队首后、主事务失败、事务成功但回执未到时中断并重开：前两种原项仍在队首，后一种该项只在历史中出现一次；重启后、手动恢复前队列零次派发。再验编辑中断、确认修改、删除、附件共享、换模和重复点击恢复，核对实际请求与落盘顺序。参考 `ConversationInboxTest`、`ChatSendControllerTest`、`ConversationCheckpointPersistenceTest`、`ConversationReferenceCleanupTest`。

## K08 以现有 Android 页面验证界面可替换

**入口**：`ChatControlSheet`、`ContextControls`、`ChatTimeline`、`TimelineProjection`、`ConversationExport`、`ChatMessageTools`、`SubagentCard`。

用现有页面接通操作、状态观察和只读查询。界面能区分用户选择、实际生效值与不可用原因，能展示等待审批、中断及可恢复范围，不从预设存否、厂商开关、气泡位置或网络状态推断。维护选区与确认继续走已有预览入口，实际操作仍由内核复核。

共享 `ContextHistory.display` 等业务含义，不共享整棵界面状态。焦点、滚动、展开、弹窗、Markdown 渲染、分块和缓存归前端；草稿保留、审批有效性和执行归属不靠组件存活。保留增量预览，不逐 token 复制整棵历史。不锁定布局、导航、组件库或视觉规范，不为将来的重写新增一套通用 UI 框架。若原型暴露出缺少的操作或状态，按真实场景补齐业务入口，不把原型的页面结构当作内核接口。

**验收**：以页面重建或替换观察者为例：A 生成中选 B，重连后仍能分别展示本轮 A 与下轮 B，停止针对 A；不再依赖旧组件持有的对象。对照进程重启后的暂停队列与同一进程切页，补充的派发状态、原位编辑和恢复操作均以会话结果为准。聊天和导出对已提交记录的来源、工具标记一致，预览不污染原件，切分支后旧确认失效。看 `ConversationPreviewTest`、`TimelineProjectionTest` 和现行维护测试。不要求做第二套前端。

聊天页的 `ChatComposerBar`、`ReasoningPicker` 从 K07 的结果展示统一推理入口、实际可调项及差异原因，不从模型名或枚举全集推断。在 A 选「最大」，切到「最大」与「超高」发出相同参数的 B，打开面板再切回 A，选择仍为「最大」；若在 B 主动改为「高」，切回 A 仍是「高」。另验「关闭」只能请求最低档、未指定与显式自动不同、渠道档位未知。核对页面所示与模拟出站一致，正式呈现见[前端专项](todo-frontend.md#思考强度的选择和实际请求)。

控件档位是输入建议，不是业务上限。例如另一端设为保留最近 60 个工具批次，`ContextPolicyPicker` 最大档位只有 40 时仍应显示真实值；仅打开页面或修改别的选项不能把 60 写成 40。

## K09 拆开 Web、诊断和会话业务

**入口**：`ConversationStream`、`ConversationRoutes`、`DebugRead`、`CrossSessionCoordinator`、`DebugApproval`、`ChatService` 的 Web 异常。

把 HTTP 异常、DTO 和 SSE 编码留在外侧。`DebugRead` 用到的 `webConfig/webOptions` 如有共同语义，只共享已筛选的值，保留各入口各自的授权和脱敏。Web、悬浮窗、语音、调试复用内核动作，不让开放给一个入口的能力自动开放给其他入口。保持 SSE 确认修订与采样预览分开。复用 K06–K08 的决定，不透传完整会话配置或按旧模板重算能力。统一的是同一操作的业务结果，不是各端功能、布局或权限完全对等。核对 `ConversationRoutes` 与 `DebugActions` 对上下文策略的范围检查，复用 K07 的规则，不因共享校验扩大可写字段。

从 `ConversationStreamRoute` 的选项刷新、Web 配置投影与诊断入口核对 K07 的推理结果。只投影各端获准的选项、拟发参数和原因，不透传连接、自定义请求体或凭据。只改同名模型的实际连接或兼容模式，验证刷新后结果与 Android 一致；查看当前执行时不拿下轮选择替代本轮参数。

对照 `ConversationTurnCoordinator.warnIfToolsUnavailable` 的非致命提示、同一步先失败再成功和整轮失败。Android、Web 与诊断不得凭收到新错误卡就认定整轮失败；不用向 Web 透传异常原文换取一致性。断线重连只恢复观察，不据此补发或清空队列。

沿诊断代发、审批续行与回执，核对哪些是通用执行归属，哪些只属于诊断。普通会话不靠诊断服务决定能否执行。保留 C05.1 的事后授权查询：本机开启记录不开放任何目标，撤权后不能继续翻页，Web 不因共用入口取得研发记录。先守住现有代发的限制；[会话协作](session-collaboration-design.md)作为第二个使用者接入时再提取共同机制，K09 不提前建委派框架。

**验收**：执行同一允许的操作得到一致结果；观察流重连不把旧预览当提交，不扩大 Web 授权。代发不能冒充本人补充，重连不自动恢复暂停队列。看 `ConversationStreamTest`、`WebSettingsTest`、`CrossSessionCoordinatorTest`。若涉及 `web-ui`，先读其 `AGENTS.md`。

## K10 划清会话提交与恢复的决策权

**入口**：`ConversationStore`、`ConversationSession.flush/checkpoint`、`DatabaseConversationStore.loadConversation`、`ConversationRepository.commitConversation`。

K10–K13 沿用 H05 的响应、补充、调用结果和关联，复验 K07.1 的队列交接与重启暂停。文中的旧符号用于定位其接替者，不恢复聚合回复写入，不重做一次性格式切换。

先就地拆职责，真实的存储契约放入 Runtime。会话负责基于最新值判定配置补齐、恢复和确认基线；存储负责读取、写前保护、主事务和提交后维护。沿用 K06A 的兼容结果，不因重开、清理或写前准备重新套用当前模板。保留现有先后关系、并发时对更新字段的保护和主事务成功的唯一确认点。不要把索引/清理成功变成工具继续的条件，也不要把异步排队视为提交。

**验收**：主事务失败时下一工具零次派发；主事务成功而派生维护失败时不重放已提交步骤。看 `ConversationCheckpointPersistenceTest`、`ConversationIndexRecoveryTest`。

## K11 解除存储对活跃会话的反向持有

**入口**：`DatabaseConversationStore` 的 `sessionLookup`、分叉与删除，`ConversationReferenceCleanup`、`ChatDraftManager`、`ConversationHistoryReader`、`ToolOutputStore`。

分叉选源、删除前停止任务、恢复草稿归属由会话侧协调。存储执行复制、读写、清理，只按需询问当前活跃引用或忙碌状态，不持有 SessionManager。覆盖排队、待发补充、提交中的输入、草稿及分叉复制期间的引用保护。归档不等于永久删除，不撤销队列或正在运行的任务。删除模板或文件夹不等于删除仍被会话引用的资源。历史可见性由内核先判定，归档实现只提供受限读写；不要让路径成为回读授权。

**验收**：分叉复制或草稿仍引用文件时不早删，最后引用解除后沿旧机制回收；迁入后有效的旧引用和新建引用均能按范围回读，失效引用不误指。看 `ConversationReferenceCleanupTest`、`ChatDraftManagerTest`、`ToolOutputStoreTest`。

## K12 搬迁 Room 与既有数据库入口

**入口**：`AppDatabase`、`AppDatabaseFactory`、`SQLiteConfiguration`、`ConversationReferences`、`ConversationDAO`、`app/build.gradle.kts`。

建立 `:core:storage`，搬迁数据库定义、DAO、迁移及必要值类型。先解开 DAO 对 `LightConversationEntity` 所在仓库文件、`ConversationReferences` 对设置定义的反向引用。核对 `WorkspaceEntity` 等记录携带的目录、挂载和 SSH 转换行为，按实际依赖拆出实现侧行为，别让数据库迁移把具体工作环境带回 Runtime。保留同一个数据库、工厂和备份校验路径。把 KSP、历史 schema、迁移测试资源和 Gradle 输入指向同一份权威目录；不要因换模块重建 schema 或重置旧检查。

**验收**：数据库 `rikka_hub` 在 H 前为版本 41（含会话归档表），以 K12 开工时实际版本和迁移链为基线，包含 H、K07.1、D 已引入的变更。版本与所有既有 schema 内容不因搬迁变化。`ArchitectureBoundaryTest` 原基线只冻结 1–39，另核对其后全部文件；保留 `Migration_38_39_Test` 及后续迁移链。用隔离样本沿正常打开与备份校验入口复验 `SQLiteConfigurationTest` 的[损坏保库规则](upstream-stability-fixes.md#数据库报损坏时保留原件)，不能绕回默认删库回调。

## K13 接入核心持久化实现，保留可替换的设置来源

**入口**：`PreferencesStore.kt`、`SettingsFields.kt`、`SettingsBindings.kt`、`SettingsRecovery`、`ConversationNodeReads.kt` / `ConversationNodeWrites.kt`、`readContext`、`PendingRestore`。

将会话仓库、附件与归档等核心读写接入 `:core:storage`，落实 K10–K11 的提交和活跃引用契约。业务裁定仍由 Runtime 完成，不在仓库重写上下文或恢复算法。

**完整应用设置可以留在 App。** 由外层将一个真实设置来源接到 K06B 的配置契约。不要为了搬 `SettingsStore` 把媒体、语音、搜索、备份等应用类型一起拖进核心模块，也不拆成两份可写设置。保留 `settings` 单实例、`providers` 等键、旧配置解码和引用核对、草稿与备份恢复的启动顺序，保持 `upload`、`conversation_tool_archives`、`chat_drafts` 的寻址，不改变备份协议。区分未存储供应商列表和用户明确清空列表；恢复或规整设置不能补回用户已删除的渠道。

**验收**：用另一配置来源驱动同一条运行时决策，无需构造完整 App 设置。再用实际存储读入旧样本、正常修改、重开，候选和来源仍在，模型仍指向原供应商，已独立的会话不再依赖原模板。看 `SettingsRecoveryTest`、`ConversationNodeWritesTest`、`PendingRestoreTest`。需要实机时只在获准且已完成 H05 切换的环境做正常覆盖安装，检查旧会话、附件/归档和供应商；未切换的日用库仍按 H05 处理，不要求清数据或逐版本安装。

## K14 分开工具选择、授权与实际执行

**入口**：`ChatToolFactory.options/createTools`、`Tool.boundTo`、`ApprovalGate`、`LocalTurnScope`、`ChildAccess`、`LocalTools`。

内核决定本轮暴露范围、资源绑定与动态复核；实现方提供环境事实、操作要求和实际执行。询问可用性不能启动权限申请。保留同一份实际工具表、单项撤权、执行归属、审批及同步屏障。分清本地派发、外部工具记录和原生权限应答，展示和批准都不是执行成功。先用定向回调切断 `LocalTools → Lazy<ChatService>`，不要传完整会话门面替代。会话历史、状态、交接请求和委派的语义仍在内核。

**宿主访问从配置端追到派发端。** 沿 `ConversationMetadataController.configure` 的 `Choice.Shield`、`ConversationOptions`、`LocalTurnScope` 和 `ChatToolFactory`，分开会话允许的范围、设备当前能提供的能力与本次操作审批。Runtime 依据工作区、执行目标和有效授权决定是否允许，不直接调用 `HostPrivilegeManager` 或读取 `BuildConfig.IS_PLAY_STORE`。授权申请返回后复核原会话和工作区，实际派发前再核对撤权；设备已有特权不等于当前会话有权使用。

**验收**：授权等待时切换工作区，旧回调不能给新工作区开通权限；只读访问不暴露 `android_shell`，撤权后旧工具表不得继续派发特权操作。复用 R1.1 场景，但在 v2 新建待审批调用：原绑定有效时重开、批准只派发一次，资源或授权变化后旧决定不能执行。反例用 H05 导入的 v1 待审批记录，任何目标均不恢复旧执行资格、零次派发。远端同名工具不进入本地执行器。看 `AgentLoopTest`、`TurnEngineTest`、`SubagentRuntimeTest`。

迁移 D 系列时验证：授权撤销后不能再派、目标工具审批不因受委派而跳过、迟到结果不重复开轮。完成本批后执行[会话协作复查](session-collaboration-design.md#k14-后复查)，只判断有无值得另行安排的变化。

## K15 提取具体工具能力

**入口**：`WorkspaceTools`、`BackgroundShellManager`、`McpManager`、`LocalTools`、`DelegationBinding.childFiles`。

建立工具实现模块（`:tools` 为逻辑名，源码目录与已有 `tools/` 开发脚本分开）。先用工作区读写和后台任务接通真实契约，再按搜索与 MCP、设备操作等独立调用链分批搬迁，不必一次读完所有工具。文件、命令、搜索、MCP、设备和诊断实现只取需要的服务；系统组件和渠道限制在宿主侧装配。用工作区事实和受限操作替代把 `WorkspaceEntity`、整个设置或 DAO 交给 Runtime。主任务和只读子任务不能因共用实现而获得相同授权。工作区、搜索和设备服务在装配侧接入；翻译、OCR 等独立业务按需复用能力，不必创建聊天会话。

**唯一可选的并行施工试点。** 先串行跑通工作区读写和后台任务，固定公共契约与基线。仅在已获 K15 施工及协作授权、可用目标和独立工作树齐备时，由设计会话判断是否将搜索/MCP 与设备工具分给不同会话；不具备条件、共用修改点过多或仍要用户传话就串行。每线限定目录、测试和返回提交，只在分支提交，不各推 `main`。公共契约、`ChatToolFactory`、`AppModule`、Gradle/CI 和合入由单一集成方负责。工作树之间的 Gradle 构建仍串行。

试点兼验会话协作：按委派、分支和提交核对乱序回报；一线阻塞时，另一线能独立交回但不能把整批报完，返工只交给对应目标。集成方审差异，按项目规则验证合并后的结果再交付，不能用各线通过替代集成验证。没有试点就说明未验并行，不阻塞 K15 正常验收。

**两条 Shell 路径分别接入。** 沿 `WorkspaceTools` 和后台命令核对本地工作区的 `host-sh`：`RootfsPatcher` 提供客户端，`HostBridgeDaemon` 经 `HostQueryEvaluator` 限定只读查询，不能以 Root 执行。另沿 `LocalTools` → `buildAndroidShellTool` 核对直接的 `android_shell` 命令策略、审批和身份要求。两者可共用 `HostShellExecutor`，不能共用放行结论。桥接和命令执行留在具体实现侧，不把 Android 服务传入 Runtime。

**验收**：对照关闭、只读、允许 Shell 三种会话选择，检查真正暴露的能力和执行身份，覆盖后端不可用与撤权。参考 `HostQueryEvaluatorTest`、`ShellPolicyEngineTest`。同一路径在主会话和受限子任务中遵守各自边界，停止目标正确。看 `WorkspaceFileToolsTest`、`SubagentSourceTest`、`PhoneUseToolTest`，保留 CI 的宿主环境专测。

## K16 让客户端驱动的模型循环脱离具体宿主

**入口**：`ChatRequestFactory`、`PromptCompiler`、`TurnAttachments`、`SessionContext`、`UsageRecorder`、`SubagentRuntime`、`LocalModelBackendAdapter`。

沿本轮准备和 `prepareStep` 收拢提示词、上下文、工具与子任务编排。注入选定的模型调用、媒体转换、环境读取、用量落盘等真实外部能力；不把 ProviderManager、Android PDF 渲染或 Usage DAO 搬入内核。沿用 K06B 的有效输入、Provider 投影和 C 系列已验收的上下文选择与复测；只接通剩余宿主能力，不另算一次维护收益。提示变量展开与维护时机是业务判断，设备信息和文件转换由宿主提供。不改上下文算法、预算或工具循环，不为 Harness 另设一套调度。保留单收集器，逐工具确认不等于整批执行完成，下一步维护不另起生成。

复跑 C05.1 的开关对照。没有诊断服务和文件实现时，Runtime 仍能独立判断、计量和提交；装配记录后，同一逻辑步的选择、重试和实际用量仍可对应。

保留 `GenerationDispatchTest` 的拒绝分类和 H02 的尝试归属。流式、非流式都核对 HTTP 状态与服务错误码；429/502 即使 JSON 正文提到输入过长也不触发缩减重发。已收到输出、用户取消、工具结果未知分别检查，不能从错误文案推断恢复动作。

迁移后复跑 K07 的推理对照。主聊天按本轮绑定，重试不重新套用下轮选择；无工具摘要沿用其独立参数与计量口径。只刷新参考目录不能改变已绑定的请求或使 `requestKey` 无故失效；真实连接和权限变化仍按原规则复核。

**验收**：一次多工具回复经历交接后仍在同一轮继续；带补充重试时，维持 H02 的步骤输入边界，不让摘要或子任务消费主会话补充。独立子任务沿用自己的授权、预算和证据范围。看 `AgentCompactionTest`、`TurnEngineTest`、`UsageRecorderTest` 及开工时的子任务预算回归。

## K17 会话持续存在，逐轮绑定执行目标

**入口**：`ConversationTurnCoordinator.sendQueuedMessage/runTurn`、`PreparedTurn`、`TurnBackend`、`TurnEngine`、`AcpTurnHost.send`。

统一的是本轮由谁接手、可以提供什么输入、如何确认或失效。客户端模型复用 Provider 的有效目标与执行段；原生智能体可提供整轮执行，按原生能力翻译操作，不再套 `AgentLoop`。同一会话同时至多一个主执行，辅助任务不争夺主回复提交权，不另建持久化 Task。保留本地跨模型接手回归，不把它当作下方跨后端模拟的替代。会话拥有排队、历史可见性和提交权；协议只能消费允许的输入、报告事件和续接结果。不能只抽 `run()` 而漏掉连接前和终态后的处理，也不能强迫两条路径在同一时点追加用户消息。能力查询和实际派发依据同一选择，执行时再校验。不要新增会话种类或强制每个协议实现模型推理接口。

**验收**：通过正常的选择和发送入口，模拟 A（客户端循环）→ B（协议端维护续接状态）→ A，使用同一会话和真实 Session/Turn 逻辑。B 只拿允许的输入，回到 A 后，B 的可见回复可参与下一轮，远端工具记录不会变成本地待执行调用，失效的续接或旧审批不可复用。在测试里直接轮换三个 `TurnBackend.run()` 不算通过；这里也不承诺真实 ACP 已能交接。客户端驱动的补充只交给匹配的执行；原生端的补充能力另议，不用停止重发或改投另一后端模拟。

## K18 分离现有 ACP 适配

**入口**：`AcpSessionTransport`、`AcpConnection`、`AcpBackend`、`AcpMirror`、`AcpPermission`、`AcpSessionBinding`。

ACP 是特殊供应商的原生能力适配，不是第二套会话系统。只迁移已有能力：把连接、协议帧、远端工具镜像和权限响应移到 `:acp`。按实际能力暴露操作，无法等价表达时不承诺效果。工作区启动由宿主提供，协议侧拿不到可写 Session。`TurnEvent` 不反向引用具体连接或权限处理器。启动前先落盘使旧绑定失效，加载失败保留原件，同意授权前经过同步屏障，仅在匹配的完整终态已确认后重绑。停止或断连不重放，历史回放不二次插入。同步迁移旧适配器源码边界检查。

**验收**：`AcpTurnHostTest`、`AcpBackendTest` 的既有协议样本能区分首次发送、正常续聊与断连失效；停止后旧卡片不能再授权。不需要真实 CLI 才能验证本批。

## K19 剥离 Android 运行环境和装配

**入口**：`ChatService.launchGenerationJob`、`PostTurnCoordinator`、`AppModule`、`ChatGenerationForegroundService`、`ChatNotificationManager`、`CrossSessionCoordinator`。

前台保活、通知、应用作用域来源、资源文案、渠道与系统服务归宿主；会话引用、任务归属、取消和后处理时序归内核。App 注入实现，不把 Koin 或 Application 变成全局入口。页面销毁不等于任务结束；换宿主只需替换平台能力，不重新定义执行、授权或恢复规则。核对语音、悬浮窗、Web、后台任务和启动恢复仍连接同一实例。此时应能明确列出待搬文件，剩余问题若仍是业务决策就先解决，不留给机械迁移。

从 `AppModule` 反查宿主特权装配：Shizuku、Sui、Root 的探测与系统授权、渠道限制、`HostBridgeDaemon` 生命周期和 `HostShellExecutor` 接线归 Android 宿主。保留会话选择和授权语义，不为去除平台实现依赖而改写旧配置。以不提供宿主特权的实现替换后，内核不依赖具体后端仍能判定能力不可用，普通聊天与非特权工作区操作不受牵连。

**验收**：沿 `ChatGenerationForegroundService.onTimeout` → `ChatService.stopGeneration` 核对 K07 的停止归属。宿主能结束自身服务；如需停止执行，将对应身份交给 Runtime 核对，不只按会话 ID 清空任务。模拟 A 释放后同会话 B 已开始才收到 A 的超时，B 和新队列不受影响；仍匹配的超时按原策略处理。切离聊天页不误停后台生成，停止只影响对应任务，后处理只执行一次。看 `ConversationSessionManagerTest`、`PostTurnCoordinatorTest`、`ChatFloatingTrackerTest`。

## K20 迁入 Runtime 本体与独立回归

**入口**：`ConversationSessionManager`、`TurnEngine`、`SessionContext`、`ChatService` 剩余业务部分、`FakeConversationStore`、`TurnEngineTest`。

按前面形成的边界成组搬迁内部实现，保持既有入口，不再改变行为。将 `TurnEngineTest` 中依赖 Web DTO、ACP 协议适配、Shell、Room 用量记录的组合场景留在对应集成侧；内核用窄替身驱动真实状态机，不以 `testImplementation(:app)`、共享源码目录或扩大生产可见性解决测试依赖。

**验收**：只请求 Runtime 的实际单测任务，确认不编译 `:app` 也能跑会话配置、发送、预览、同步提交、失败恢复、D 系列跨会话派发与结果接续及 K17 的切换场景。用真实状态机覆盖 H 的候选与补充、C 的上下文选择、K07.1 的入史交接和重启暂停；真实 SQL 原子性和设备行为另在存储、宿主侧验证。再由正常 App 检查验证装配。只看 Gradle 任务计划不算跑过；此处不要求已有独立服务器宿主。

## K21 收口并结束本轮

**入口**：`settings.gradle.kts`、各模块依赖、`tools/fast-check.sh`、`tools/pre-push.py`、本地与 CI 测试清单、CI 工作流。

从生产依赖和实际测试结果反查：删掉临时转发、重复配置映射与不必要的公开入口，核对新模块任务、过滤、测试资源、CI 报告与代码导航。更新[生成链路](references/chat-generation-pipeline.md)及受影响的现行说明。不要为了目录美观再批量改名。

**完成标准**：内核独立回归与 App 集成都成立。旧记录兼容，K06 的配置归属、Provider 续接、上下文与授权在组合后仍然正确。检查是否还有绕开内核的写路径，或必须靠页面、具体 Service 和全局设置才能做出的执行决策。能用另一观察者和配置来源验证同一业务行为即可，不以清空 `:app`、纯 JVM 或替换现有 UI 为门槛。

**跨批验收**：在迁入会话中新开一轮 v2 执行。A 并行读取，用户补充限制并另排一项，随后切换下一轮选择到 B。让 A 的下一步发生一次重试，确认不改投、历史只记一次补充。在有已提交结果的可续断点中断并重启，队列保持暂停。显式由 B 接手后，对照实际输入、工具派发次数及来源；恢复队列也不能重放旧操作。分别用 Runtime 回归和 App 集成结果说明哪一层提供了保证。

到此停下，交整体审阅。先从原始场景复核组合后的实际结果。例如，导入的旧会话在模板删除后能否按原配置开新一轮，v2 产生的执行在换模型接手时是否保留已完成的工作而不沿用旧授权？再串联 C04 与 D 系列：施工报告经整理、换模、重开和分叉仍是证据，不变成用户决定或新授权；旧后台结果和停止请求不能作用到后继执行。独立编译通过或最后一批验证通过，都不能代替这些结果。审阅后按[文档维护规则](README.md#如何使用与维护这些文档)核对长期知识、剩余需求和计划退役。
