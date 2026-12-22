# RikkaHub 执行基座渐进重构计划 v4.0 · 工程施工版

**适用分支**：`feat/gemini-file-api`　**编制基线**：`799193b7`　**首读文件**：本文

> **当前入口 → [Phase 01 · 配置安全、脏节点持久化与 Web 脱敏](refactoring/phase-01-safety-persistence.md)**。当前 **01A.2**（01A.1 隔离故障专项暂缓），先核对该页交接与 [Phase 00 基线证据](refactoring/phase-00-baseline.md#最新交接)。

本文、九份施工单与[统一运行时验收手册](refactoring/acceptance.md)替代 v3.1 单文件方案。总纲管理跨阶段决策、阶段状态和当前入口；施工单管理批次、局部契约与证据；手册维护复用卡，不另设进度表。**开始一次工作通常只需要总纲和当前施工单**，准备真机验收时再读手册规则和指定卡。仓库规范与本批真实源码仍须阅读。

## 1. 目标与取舍

RikkaHub 要在 Android 和 Web 上稳定承载长会话、多步工具调用、PRoot/SSH 工作区和外部 Agent。本次只替换一轮执行的组织方式，保留成熟交互和领域数据。判断重构是否有用，看新增后端是否还得改本地循环、改流式展示是否还得动持久化、加工具是否还得维护多套注册入口。

- **不重写**消息树、Compose/React 前端、现有 Provider 传输与反代兼容层；不为追赶上游合并牺牲分叉能力。不重建第二套聊天系统再整体切换。
- **先保行为再换实现**。复用 `ConversationSessionManager`、`ConversationAction`、`AgentLoop`、`ChatRequestFactory`、`ContextProjection`、`SessionContext` 等现存能力。目标架构中的名称表示职责，不要求逐个建类、建模块或更名。
- **设计冻结，进度可变**。只有实际源码、测试、协议、测量或明确产品需求改变决策时，才修订受影响的契约并说明依据。不要在每次开工前重做整体方案评审。
- **成功可以分段交付**。00–02 验收后，安全、增量存储和本地执行内核就是一项完整成果。ACP 等能力另有验收；未做子代理或高级缓存不否定前面的交付。没有测量，不宣称加速或缓存命中提升。

## 2. 如何读要求

| 级别 | 决策权限 |
| --- | --- |
| **MUST** | 不得削弱的行为、兼容、安全与验收条件。不能满足就停在可恢复边界，写明阻塞，不能改弱测试来过关。 |
| **SHOULD** | 首选实现。允许依据源码、测试或测量选更简单的等价方案；记录偏差、理由和验证。 |
| **MAY** | 可选优化或独立产品能力。无收益证据可不启动；改变产品范围、删除用户能力、改变授权或做不可逆迁移须先取得维护者确认。 |

阶段表中的「核心 / 演进 / 选做」决定**是否启动**，三种级别决定**启动后怎么做**。选做项一旦启用，相关 MUST 同样生效。现有保证从第一天起不得退化；新增保证在负责阶段落地，过渡缺口要显式记录，禁止在 Phase 00 把目标状态冒充现状。

## 3. 稳定外壳（MUST）

1. `Conversation → MessageNode(selectIndex) → UIMessage → UIMessagePart` 可读旧数据。单轮多步追加在同一助手消息，保留所有分支、模型快照、工具输入输出与注解、图片、`ServerTool`、`Notice`、思考来源/签名/密文、`stepIndex`、`followingPartCount`、`committedPartCount`、`outcomeUnknown`、`usage` 与 `lastUsage`。不为执行引擎拆表搬迁聊天记录。
2. 保留会话引用计数和空闲回收、初始化与写锁、`incarnation`、`jobToken`、队列与后台唤醒、`ChatDraftManager` 的按助手草稿及所有权移交。滚动锚点、重生成分支、断点卡、语音、悬浮窗、通知和跨端操作不得静默退化。
3. `data/ai/context/` 与 `ConversationEntity.context_state` 保持兼容。单条排除、保护、水位、一次性恢复、交接链与分支选择继续生效。**工具执行 checkpoint、上下文 handoff、Web 提交序号是三件事**。参阅 `docs/context-management.md`、`docs/conversation-debugging.md`。
4. `ConversationEntity.nodes` 仍写 `"[]"`，节点表才是消息存储。会话列表的持久化 `preview` 摘要列不等于流式 `TurnPreview`。附件、归档、分叉和删除按实际引用管理。
5. 保持 `filesDir/conversation_tool_archives/{conversationId}/{archiveId}.txt`、`filesDir/upload/`、`filesDir/skills/`、`filesDir/workspaces/`、`filesDir/media_creation/`。容器内 `/tool_outputs/` 是临时共享路径，不能充当持久归档。

## 4. 五个执行不变量（MUST）

| 编号 | 约束 | 可观察的失败信号 |
| --- | --- | --- |
| A · 单一权威 | 已加载的 `ConversationSession` 是产品层唯一真相。只在最新内存状态上做变换。远端 session 是镜像，旧快照不能整份写回。 | 迟到任务复活删除会话；改标题丢消息；加载覆盖新分支。 |
| B · 单一提交路径 | Backend 只交付结构化事件；不直接改 `Conversation`、写 Room 或操纵节点。Provider 和工具不得绕过宿主提交会话。工具自身业务副作用与会话写入分开。 | 两套循环、两次扣量或 Backend 自行持久化。 |
| C · 明确工具所有者 | 区分 `RIKKAHUB_LOCAL`、`ACP_REMOTE_AGENT`、`ACP_CLIENT_BRIDGE`、`SUBAGENT`。执行、审批与展示分离；来源不明不得自动执行。 | 同名远端工具触发本地实现，或历史回放再次派发。 |
| D · 预览隔离 | 流式输出只更新瞬态层；普通 `flush`、元数据写入和回收不能提交它。只有显式操作、同步 checkpoint 或终态收尾能改变已提交内容。**可展示的中断内容不等于可重放的完整步骤。** | 随机落盘半截工具参数，或 Stop 后已经收到的正文消失。 |
| E · 生命周期 | 长任务关联 `conversationId`、`turnId` 和所有权/取消句柄；同步持久化屏障失败不得启动副作用。区分等待审批、暂停、完成、失败、取消；旧执行不能清理后继任务。显式后台任务要有可追踪的移交、停止与通知规则。 | 双重终态、失去归属的命令、取消后写回或重启自动重放。 |

## 5. 五条工程红线（MUST）

1. **配置先保原件，再动序列化。** 01 先处理 `PreferencesStore.kt` 的文件损坏替换、迁移、解码、直接写入和 `halt(1)`。原子快照至 `noBackupFilesDir/settings-snapshots/`；坏单项隔离，整体失败只读，未经明确恢复不准默认值覆盖原件。
2. **QuickJS 不是死依赖。** 即使删除 App 的 `JavascriptTool`，保留 `common/build.gradle.kts`、`search/build.gradle.kts` 和 `gradle/libs.versions.toml` 的 QuickJS，保护 `QuickJSFetch` 与 `CustomJsSearchService`。只评估去掉 App 直接依赖；JVM substitute 另验。
3. **旧设置能读。** `JsonInstant` 和 `:ai` 保持 `ignoreUnknownKeys = true`。未知字段和未知多态 `type` 不是一回事。先逐项容错 `localTools`，后迁移稳定字符串 ID，最后才删除旧工具。旧配置、备份和新配置走同一兼容规则。
4. **Room 历史不可删改。** `app/schemas/me.rerere.rikkahub.data.db.AppDatabase/1.json` 至 `36.json` 及后续已发布版本全部保留。表列变更从届时版本递增，提交新 Schema、迁移实现和迁移测试；自动删除要有明确的 `AutoMigrationSpec`。不能靠清库或破坏性回退解决。
5. **旧 RP 先断执行，后清 UI。** 05 移出模板、历史占位符、动态注入、输入输出正则四类改写。保留仅 System 段的变量展开与稳定取值；历史代码、JSON、签名原样保留。08 才按确认范围清理 UI 和旧字段。

## 6. 目标执行路径

```text
Android / Web / 语音 / 诊断命令 → ConversationFacade → Session 管理与动作调度
                                              │
                                      TurnEngine（每轮一个宿主）
                                        ├─ LocalModelBackend → AgentLoop → 现有 Providers
                                        └─ AcpBackend → stdio JSON-RPC → 外部 Agent
                                              │ 两者产生同一族富消息事件
                                              ▼
                           顺序归约 → ConversationSession ┬─ preview → 仅展示
                                                          └─ committed → saveDelta → 提交通知
```

本地工具由既有循环在执行权、审批与屏障成立后调用 `ToolRuntime`；远端工具只镜像或响应明确的桥接请求。`WorkspaceRuntime` 提供环境，不成为另一个会话存储。跨会话协调器只走窄命令接口；可选子执行使用独立内存宿主。兼容层可短期共存，但同一事件只能有一个写入者。

## 7. 路线图与进度（阶段状态只在这里登记）

| 阶段与施工单 | 进入条件 | 独立成果与优先级 | 状态 |
| --- | --- | --- | --- |
| [00 · 基线与门禁](refactoring/phase-00-baseline.md) | 干净基线或已隔离他人改动 | 核心：默认门禁、请求与协议样本、00C 真机行为基线 | 已验收 |
| [01 · 配置、存储与 Web 脱敏](refactoring/phase-01-safety-persistence.md) | 00 | 核心：配置可救、增量写、出口无密钥 | 施工中 |
| [02 · 会话与执行内核](refactoring/phase-02-turn-engine.md) | 01 | 核心：双速会话、统一执行与调用入口 | 未开始 |
| [03 · 工具与工作区](refactoring/phase-03-tool-workspace-runtime.md) | 02 | 演进：所有权、门控、归档、环境；DSL/视图可分批 | 未开始 |
| [04 · ACP 后端](refactoring/phase-04-acp-backend.md) | 02、03 核心批次 | 演进：第二后端、审批、取消与对账 | 未开始 |
| [05 · 请求编译](refactoring/phase-05-prompt-compiler.md) | 02、03 核心批次；默认在 04 后 | 演进：投影、去污染、附件复用；高级缓存选做 | 未开始 |
| [06 · 子代理与并发](refactoring/phase-06-subagent-concurrency.md) | 02、03 核心批次；子执行复核 05 | 选做：两项独立产品能力 | 待决策 |
| [07 · 协调器与双速 Web](refactoring/phase-07-coordinator-web.md) | 01、02、03 核心批次；不依赖 06 | 演进：诊断与双速 SSE；类型生成选做 | 未开始 |
| [08 · 凭据、备份与清理](refactoring/phase-08-credentials-cleanup.md) | 01；按子项复核 03、05、07 | 专项决策：迁移、删除、资源清理分别批准 | 待决策 |

按编号推进；先决条件只表示技术依赖，不允许擅自跨阶段。阶段状态用「未开始 / 施工中 / 待验证 / 阻塞 / 已验收 / 待决策 / 已暂缓」。进入待决策项，列出收益、代价和默认保留行为，取得范围决定再开工或暂缓。暂缓写明原因与重启条件，不能记为通过。收口时同步更新本表和顶部入口；下次会话才进下一阶段。

## 8. 施工与退出纪律

**一个会话最多一个 Phase，一个 Phase 可有多个批次。** 每批是可验证、可提交、可回退的行为变化。单主线模型亲自读、改、验，不派发写代码子代理。产品的子代理功能与施工方式无关。

1. 先读 `AGENTS.md`、`tools/FAST_CHECK.md`、`../LOCAL_BUILD.md`，触及前端再读 `web-ui/AGENTS.md`。运行 `git status -sb`、`git log -1`；核对交接记录和实际分支。发现冲突先隔离，不能覆盖他人修改。
2. 用 `git grep` 定位定义、调用、测试、序列化与注入点，完整阅读相关源码，核对挂起点、锁顺序、取消和写入时机。先列本批改动、明确不做项、测试与回滚点。源码决定现状，MUST 决定目标；冲突时记录并解决，不照抄伪代码。
3. 先补能区分新旧行为的测试，按模块迭代；收口执行无 `--tests` 的 `./tools/fast-check.sh pre-push`，双端或 Web 用 `--with-web`。`app --tests` **替换**默认筛选。核对 `tools/app-core-tests.txt`、CI 与当次 JUnit，`--plan` 不是执行。`web` 只保证类型检查，不证明交互正确。
4. 触及资源跑 `resources`；触及非 App 模块补相应测试。基线 ARM64/PRoot 的 `pre-push` 默认不含 workspace，按需单跑 `./tools/fast-check.sh :workspace:test`；桌面也看实际任务。全程串行 Gradle、保留 `--no-daemon` 与既有内存限制，不调大堆，不常规 `clean`；不在本地跑 `assembleGithubRelease`、`bundlePlayRelease`、R8 或全仓 `spotlessCheck` / `spotlessApply`。长检查后台运行并等待结果。

### 两个交付点，四层证据

- **代码批次**：L1 编译/资源/类型检查 + L2 确定性测试与回放。通过本批本地要求后，可按仓库规则提交、推送并由 CI 构建。提交或交付 APK 不代表阶段验收通过。
- **运行时验收**：按施工单选卡。L3 以[真实 APK 上的调试对话](refactoring/acceptance.md)为会话业务首选，主动驱动或被动观察；L4 独立检查真实界面、磁盘、进程、网络与权限边界。调试回读不能独自证明其自身、落盘或副作用次数。00C 先用重构前版本建立对照；关键切换和阶段收口用已确认安装的候选，不需要每次编辑都装机。
- **关闭阶段**：等构建、安装、授权或必验结果时维持「待验证」或「阻塞」，不得切换顶部入口。按卡记录 `PASS / FAIL / BLOCKED / INCONCLUSIVE`、适用范围与独立证据。若重新安装导致会话中断，下一次先完成原批次验收，不默认重发操作。

### 每阶段退出检查（十项）

- [ ] 1. 必选批次与已启用子项的定向、集成及要求的环境检查有结果；没运行的不能写通过。
- [ ] 2. 旧聊天、分支、签名、工具结果和引用归档可恢复；用脱敏样本，不提交用户数据。
- [ ] 3. 相关 Android 交互无退化；触及 Web、设备或外部进程时另有对应验证。缺设备的必验项标「待验证」。
- [ ] 4. 没有新增全局 `getKoin()` / `KoinComponent` 隐式依赖。
- [ ] 5. `:app` 请求与执行链不新增 `provider is ProviderSetting.Xxx` 分支。
- [ ] 6. 流式临时态没有新增误落盘路径；02 起完整满足 D，前置基线缺口不可冒充已修复。
- [ ] 7. 没有 Backend 越过引擎改写会话或写库；没有第二条执行循环。
- [ ] 8. 新逻辑有正常、边界、失败、取消及适用的崩溃恢复测试，核实它们实际被选中。
- [ ] 9. 受影响模块单测已运行；按施工单核对必验卡、构建身份、独立检查和授权外部调用证据，未覆盖项不可当作通过。
- [ ] 10. 差异可审查、提交可定位、回滚可执行。迁移另有数据恢复方案；按仓库交付规则报告推送与 CI 状态。

## 9. 跨会话接力

每批更新当前施工单末尾的**最新交接**：批次与结果、可定位提交、实际变更/设计偏差、运行命令与证据、未验证项、阻塞/回滚、下一步。与代码同提时用唯一提交标题，后续可补 SHA；不写自指哈希。阶段字段按总纲更新，具体批次只改施工单顶部和末尾。只保留必要决策与最新状态，详细历史交给 Git。未达验收线不移交为完成。

**交接记录格式**（示意，不是已完成的批次）：

```text
批次 / 状态 / 提交线索：
已改行为 / 与计划的偏差及理由：
实际命令、环境、JUnit 或 CI 证据：
适用时：已装构建来源 / 调试卡号与四态结论 / L4 独立检查 / 清理：
未验证、失败或暂缓项 / 回滚方式：
下一步：具体文件、首个动作和通过条件
```

**新会话直接复制：**

> 读取仓库 `AGENTS.md`、`tools/FAST_CHECK.md`、`../LOCAL_BUILD.md`、`docs/architecture-refactoring-plan.md`，按总纲当前入口读取施工单及交接，核对 Git 和真实源码。只推进当前阶段最小可交付批次，不用写代码子代理。先说明范围、回归点和回滚；遇到待决策或阻塞先说明，不擅自跳过。按 MUST 验证，优先复用现有实现。进入真机验收时读 `docs/refactoring/acceptance.md`，按卡确认构建和授权；缺条件时记录并交接。收口回写证据、进度与下一步，按仓库规范交付；未验证内容如实列出，不跨阶段施工。
