# Phase 00 · 基线契约与可信回归门禁

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 下游：[01 配置与持久化](phase-01-safety-persistence.md)

**当前批次：00A–00C 均已验收。** 证据在[最新交接](#最新交接)，下文为复现规程，不自动重复派发。下次会话进入 [01A.1](phase-01-safety-persistence.md)。

## 1. 要交付什么，不做什么

**MUST**：00A/B 在离线环境回答三个问题：用户原来能做什么？实际请求与事件顺序改变了什么？默认收口是否真的执行了保护这些行为的测试？交付可重复执行的测试、已审阅的样本、门禁清单和一份可定位的运行记录。

不改生产循环、锁、配置或数据库实现，不接入 ACP、不创建空后端或重写 Provider。00A/B 不启动真实 Agent、不调用付费 API。00C 仅在用户授权后用现有 APK 和专用样本做真机对照，未授权不产生额外调用。v3.1 中的 `TurnEvent`、`TurnBackend`、`ToolExecutionOwner`、`WorkspaceSnapshot`、`AcpSessionBinding` 在这里先以场景和期望定义契约，生产类型在首个真实消费者出现时落地。若必须提取生产接缝才能观察行为，单列最小无行为变化提交并说明理由。

## 2. 必读入口

| 范围 | 仓库入口与核对点 |
| --- | --- |
| 本地与 CI | `tools/fast-check.sh`、`tools/app-core-tests.txt`、`tools/tests/test_fast_check.py`、`.github/workflows/build-fileapi-debug.yml`；看筛选接在哪个 Gradle 任务后，不能只看任务名。 |
| 会话 | `app/src/main/java/me/rerere/rikkahub/service/` 的 `ConversationSession.kt`、`ConversationSessionManager.kt`、`ConversationInbox.kt`、`SessionContext.kt` 和 `ChatService.runTurn`。读同包测试 `ConversationSessionTest`、`FakeConversationStore`、`ConversationSessionManagerTest`、`ConversationInboxTest`。 |
| Agent | `ai/src/main/java/me/rerere/ai/agent/Agent.kt`、`AgentLoop.kt`、`ui/StreamChunkHandler.kt`、`ui/Message.kt`、`ui/UIMessagePart.kt` 与 `AgentLoopTest`。 |
| 消息与请求 | App 的 `data/model/Conversation*.kt`、`data/ai/ChatRequestFactory.kt`、`data/ai/context/`；AI 的 `provider/ProviderManager.kt`、`provider/providers/`、`ai/src/test/resources/stream-traces/README.md`。 |

## 3. 00A · 先证明测试确实在跑

编制基线 `799193b7` 两个核心测试类各有 27 个 `@Test`；共享清单对 `ConversationSessionTest` 仅选 `only interrupted tail*`。这是静态盘点，**不是执行成绩**。App 的 `data.model.Conversation*Test` 不覆盖 `service` 包。开工时复查，不把 27 写成永久断言。

1. 在任何修改前检查工作树、两端入口和实际过滤器。用下面的命令建立未改生产代码的对照。串行运行，长任务后台执行；每次完成即记下报告，后一个 App 任务可能覆盖同一路径。

```bash
git status -sb
git log -1 --oneline
./tools/fast-check.sh pre-push --plan
./tools/fast-check.sh app --tests 'me.rerere.rikkahub.service.ConversationSessionTest'
./tools/fast-check.sh ai
./tools/fast-check.sh pre-push
```

2. 对照本次命令退出码、Git 元数据下的 `fast-check-logs`、`app/build/test-results/testGithubDebugUnitTest/` 与 `ai/build/test-results/testDebugUnitTest/` 的 JUnit XML。按测试类和方法核对执行、失败、跳过，区分 `FROM-CACHE`、`UP-TO-DATE`、`NO-SOURCE` 和没有匹配。缓存结果须可关联到当前任务，旧文件不能证明本轮命中。
3. 区分既有产品缺陷、测试本身不稳定、Android/宿主依赖、环境故障和新回归。稳定且平台无关的会话用例优先整类纳入共享清单；若只能部分纳入，逐项记录排除原因、替代验证位置及负责人。不能删除失败断言、无限重试或静默跳过。PRoot 特有进程树差异留给相应 CI 任务，必要用例无执行位置则阻塞。
4. 确认 CI 读取同一清单且保留额外 host/phone 组；仅在必要时调整脚本或工作流。若动了包装器或其解析规则，运行下面的包装器自测。默认收口**不加** `--tests`；单独定向跑绿不等于进了门禁。

```bash
python3 -m unittest discover -s tools/tests -p 'test_fast_check.py' -v
./tools/fast-check.sh pre-push
```

**00A 出口**：在交接中填「基线 SHA / 平台 / 类名 / 定向命中 / 默认命中 / 跳过或失败及归因 / CI 证据」。至少能按方法名证明失败保存、取消等待、任务替换、元数据竞态与断点抢占受保护。无可用证据时保持待验证。

## 4. 00B · 既有行为与请求样本

**SHOULD**：按 00B.1 行为、00B.2 请求、00B.3 ACP 独立提交。先找现有断言，缺哪一项补哪一项，不复制同义测试。每项新增测试要接入实际门禁。

### 00B.1 保护行为，不固化缺陷

| 场景 | 必须观察到的结果 |
| --- | --- |
| 同轮多步、思考与工具交错 | 同一助手消息；签名、密文、来源、后续 Part 计数与批次对应；`usage` 累计，`lastUsage` 只反映最近请求。 |
| 参数截断、EOF、重试 | 半截工具不派发；失败步骤的临时内容不重复合并；持久化/收集器错误不当网络重试。 |
| 副作用、拒绝与回答 | `outcomeUnknown` 持久化成功后才执行；屏障失败调用数为零；恢复需要新决定；`Denied`/`Answered` 不进入工具实现。 |
| 取消、断点与审批 | 已完成输出不丢；Stop/失败可显示部分正文，续跑只回滚未提交尾部；慢写未完成不释放任务槽；双击和旧任务不能替换新任务。 |
| 会话与并发 | 用 `FakeConversationStore.beforeWrite` 和可控挂起点验证最新状态、写失败重试、改标题/置顶、删除/撤销、空闲回收、排队审批、草稿附件、后台 Notice。不要靠固定 sleep 排序。 |
| 旧数据 | 合成或脱敏的旧消息、缺可选字段、分支、工具归档、附件、签名忽略偏好、上下文排除与交接链；加载、分叉、重开后语义一致，不执行工具。 |

把“普通 flush 可能碰到预览”等已知缺口记录为后续目标，**不要把错误现状写成必须保留的快照**。现有测试替身不能证明 SQLite、文件系统或真机行为。

### 00B.2 五种请求格式与账户适配

不要把 `ProviderManager` 的五个注册名与五种请求格式等同。基线 ChatGPT、Grok 复用 `ResponseAPI`，仍须保护它们各自的适配差异。

| 请求格式 | 起点 | 最小对照 |
| --- | --- | --- |
| OpenAI Chat Completions | `ChatCompletionsAPI.kt`、`ChatCompletionsRequestMessageTest` | roles、工具定义、调用/结果分组、多模态 |
| OpenAI Responses | `ResponseAPI.kt`、`ResponseApiRequestMessageTest` | input、推理密文、调用 ID、服务端工具 |
| Google generateContent | `GoogleProvider.kt`、`GoogleRequestMessageTest` | contents、签名、文件引用、工具组合 |
| Google Interactions | `InteractionsAPI.kt`、`InteractionsApiTest` | 交互输入、续轮、工具结果及思考回放 |
| Claude Messages | `ClaudeProvider.kt`、`ClaudeRequestMessageTest` | system、thinking、tool_use/result、缓存标记 |

复核 `ChatGPTProviderTest`、`GrokProviderTest`、Vertex/反代兼容与视觉书测试。**MUST**：用真实构造路径离线获取请求 JSON，不把生产构造器再调用一次当期望值。固定时钟、随机 ID 和伪资源；仅归一明确的非语义易变值。保留数组顺序、字段有无、签名、关联 ID、工具参数和缓存控制。请求语义黄金样本与 05 的前缀字节检查分开。

已有 `stream-traces` 是**响应**回放，继续使用，不能代替请求样本。夹具只使用合成内容或人工脱敏的授权样本，不录凭据、真实路径、私人对话或授权头。更新期望值必须解释逐项差异，常规测试只读，不自动重录。

### 00B.3 八类 ACP 离线轨迹

每条轨迹包含方向、原始 JSON-RPC 帧、能力声明、期望语义和来源（合成/脱敏实测）。先查仓库样本；缺样本按 [04 协议契约](phase-04-acp-backend.md) 构造，禁止把合成称为实测。00 验证 JSON、顺序、关联、可重复读取与预期表自洽；04 接入真实实现后才称为 Backend 行为测试。

| ID | 输入 | 期望语义 |
| --- | --- | --- |
| A1 | 初始化成功，`session/new` 报认证错误 | 明确未认证，不产生虚假会话 |
| A2 | `agent_message_chunk` 多帧 | 同轮同消息，正文顺序正确 |
| A3 | `agent_thought_chunk` 与正文交错 | 类型和顺序保真，不伪造思考签名 |
| A4 | `tool_call` + 多次 `tool_call_update`，含重复状态、仅 `pending` | 一个工具块；不自动弹审批、不本地执行 |
| A5 | `session/request_permission` → 允许 | 原 RPC ID，选择请求提供的选项 ID，仅回复一次 |
| A6 | 拒绝 → 工具失败 → `end_turn`，无正文 | 工具仍失败，合法保存，不补成功正文 |
| A7 | 生成中或待审批时取消，随后迟到更新 | 取消待决权限、旧帧不污染后继轮次 |
| A8 | `session/load` 两次、缺尾、历史冲突、无加载能力 | 幂等补尾或失效重建，不重复追加、不重演动作 |

## 5. 00C 重构前的真机调试基线

**MUST**：在首次生产行为改动前，用[统一验收手册](acceptance.md)建立可复用的 L3 对照。不是再开发测试系统，也不是要求将来重放一模一样的模型回答。先读 [跨对话调试](../conversation-debugging.md)，核对当前版本的 `service/{DebugActions,DebugRead,ChatDiagnostics}.kt` 和 `data/ai/tools/local/DebugTools.kt`。本批只用现有能力。

1. 记录**实际安装的重构前构建**及对应代码 SHA、CI/产物来源。可复用可追溯的稳定 APK；若与计划基线不同，先核对差异是否影响场景。纯文档提交不是新 APK，不能拿当前 HEAD 冒充已安装版本。缺工具或构建身份时先交接，不修改生产代码绕过。
2. 用户准备两个已保存的合成对话：T01 供消息/普通发送，T03 至少有一条可编辑的近期正文。调试助手获准读取这两个目标，主动动作逐次由本机确认即可，不要求连续租约。先说明计划：两次短目标生成，另有调试模型和可能的后台费用；具体上限由用户决定。
3. 按下表运行三张必验卡。每张用唯一标记记录动作前后变化；普通生成不与其他操作并发，若同用 T01，区分已有分支和本轮新增节点。

| 顺序 | 必验卡 | 基线证据 |
| --- | --- | --- |
| 1 | [E2E-MSG-001](acceptance.md#e2e-msg-001) · 主动 | 只添加、编辑、选回原分支；核对两条消息与选中状态 |
| 2 | [E2E-RUN-001](acceptance.md#e2e-run-001) · 被动 | 用户真实发送，核对新轮、消息和可见终态 |
| 3 | [E2E-CTX-003](acceptance.md#e2e-ctx-003) · 主动 | 同轮 `ORIGINAL:PINNED`、请求形态与预算，结束后解除测试保护 |

**SHOULD**：条件合适时把 [E2E-RUN-002](acceptance.md#e2e-run-002)、[E2E-RUN-003](acceptance.md#e2e-run-003)、[E2E-QUEUE-001](acceptance.md#e2e-queue-001)、[E2E-ARC-001](acceptance.md#e2e-arc-001) 作为 01/02 前的扩展对照，事先另报成本。不要为了录基线提前启用 ACP 或执行真实写工具。

**00C 出口**：按手册在本页交接留下脱敏基线：版本链、设备/模型、样本构造、模式、三卡逐项证据和结论、已知缺口、清理结果。后续用同一构造和预期复测，不复用旧短 ID。区分历史缺陷、环境问题和观测盲区；必验项未完成或不通过时写明阻塞，不能把历史缺陷写成正确行为。追加观测字段须有实际失败案例另行评估，不能为过卡扩大权限。

## 6. 验收、回滚与交接

**MUST**：执行 `./tools/fast-check.sh ai`、`./tools/fast-check.sh app`、`./tools/fast-check.sh pre-push`，并按总纲核对当次明细。能从干净基线定位样本、离线复跑并解释测试选择，列清真机/外部验证缺口。00C 单独核对三张卡的运行记录，离线测试通过不能关闭 00C。门禁和样本分别可回退；若回退门禁，恢复到已知可靠的显式定向命令并阻止依赖阶段宣称通过。

### 最新交接

**00A · `270a777b`**。`feat/gemini-file-api` 从干净的 `7a62359d` 开始，Android ARM64 / Ubuntu PRoot；未改产品代码。本地和 CI 共用 `tools/app-core-tests.txt`，不改任务顺序、CI 的 workspace / host / phone 组或本地内存限制。下列均为对应任务的 JUnit 明细，无失败、无跳过。

| 本地检查（按顺序） | App | AI | 证据摘要 |
| --- | --- | --- | --- |
| 改前整类 `app --tests 'me.rerere.rikkahub.service.ConversationSessionTest'` | 27 | — | 实跑；包括取消、故障和竞态 |
| 改前 `ai` / `pre-push` | 默认 170（缓存恢复） | 333（增量，AgentLoop 27） | 默认仅选会话 `only interrupted tail*` 一项 |
| 00A `pre-push` | 221（实跑） | 333（增量） | 原 170 全保留，Session 27、SessionManager 6、Inbox 19 |

对照定向与默认 JUnit 类名和方法名集合，覆盖 `failed stream persists partial content for a recreated session`、`cancelled generation waits for partial content to be persisted`、`replaced job finishing late cannot clear successor or advance queue`、`concurrent pin toggles persist in order without replacing streamed messages`、`only interrupted tail can claim resume slot and double tap never replaces first job`。包装器自测 27/27，新增断言同时保护 `app` 与 `pre-push` 的整类选择。回退门禁必须显式跑三整类，不能凭旧默认结果放行。

**00B.1 · `eef99a89`**。用 `FakeConversationStore.beforeWrite` 验证失败后仍从最后成功基线追写最新消息和标题；在真实 `runAgent` 上核对多步签名、来源、密文、工具屏障和 Part 计数；`app/src/test/resources/conversation/legacy-branches.json` 是合成的旧格式，经过解码、分叉、再编码、重开，保留未选分支附件、归档引用及签名偏好，不误判断点。沿用 `ConversationMessagesTest`、`ContextV2Test`、`ToolOutputStoreTest` 的恢复、旧交接、排除与文件生命周期测试。`pre-push` 实跑 App 223、AI 334 全过。不宣称覆盖真实 Room。

**00B.2 · `a1a44aae`**。`ai/src/test/resources/request-goldens/` 五份合成完整 JSON，`ProviderRequestGoldenTest` 执行真实请求构造器，网络调用视为失败。初次尝试拦截 HTTP 受 JVM Android Log 桩限制，改用已有构造入口（两条 internal、三条测试侧反射），未全局关闭异常。先用空对照检查五条确实会失败，审阅后固化只读期望。`ai --tests '*ProviderRequestGoldenTest'` 5/5，`ai` 339/339 实跑，含 AgentLoop 28、ChatGPT 13、Grok 8、Google 兼容 7、视觉书 5、响应轨迹 12。不是线上兼容或缓存命中证明。

**00B.3 · `ae7ee53f`**。`app/src/test/resources/acp-v1/` 保存 A1–A8 共 9 份合成文件（A8 有/无 load 分开），`AcpFixtureTest` 只验证双向帧顺序、关联、预期与负例，不实现或验证生产后端。`app --tests '*AcpFixtureTest'` 11/11；默认 `app` 234/234 实跑并命中这 11 项。相对原默认 App 170，新增选中 51 项已有测试、2 项会话/兼容回归、11 项 ACP；AI 原 333 增加 1 项多步和 5 项请求。没有删除旧断言。

**00A/B 本地收口**：包装器 27/27。默认 `./tools/fast-check.sh pre-push` 通过（AI 和 App 两个测试任务均为 `UP-TO-DATE`）。逐类、逐方法比对当次 XML 与上面的模块实跑，AI 339 + App 234 = 573 项完全一致，失败/跳过均为 0；原 503 项全保留。ARM64 默认不含 workspace，CI 与真机证据单列。

**回滚**：00B.3、00B.2、00B.1 可逆序独立回退（夹具与使用它的测试同退），不涉及生产数据。若需回退 00A 则按前文显式执行三类测试。00A/B 的 CI 用对应测试提交核对，不以旧版 APK 的构建成绩顶替。

**00A/B 独立 CI**：`ae7ee53f` → GitHub Actions `50878008539`，`Unit Tests` 和 `Build APKs (arm64)` 成功。核对该 Run 的 `unit-test-reports`，以模块、类和方法名对照本地：AI 339、App 265、workspace 65，共 669 项通过，失败与跳过均为 0。包含本地全部 573 项，另有 31 项 App 与 65 项 workspace。已产出 ARM64 Debug 与未签名 Release；这不是 00C 的装机版本。

### 00C 执行记录 · 三张必验卡通过

**构建与环境**：2026-12-21（UTC），Android 真机、`3.4.0`、standard、`deepseek-flash`，两目标均无工作区。维护者确认在用 `27b1e519`（Run `50787229893`）。对比至 `ae7ee53f` 仅变更测试、工具及文档，无生产源码、资源或打包配置变动；采用该重构前 APK，未将 CI 新包当作装机证据。验收规程 `7a62359d`。

**样本与授权**：T01 从一条普通用户消息开始；T03 已有一条近期、未被保护的合成识别码正文 P。两者初始均空闲、无队列与待审。仅对专用目标操作；第一个动作单次批准，其余五个使用维护者明确许可的连续授权。以下 R1–R6、U1/U2、A/B、P 均为本轮脱敏关联代号，序号按目标独立计算；复测需重新取得目标、消息 ID 和版本。

| 卡号与模式 | 证据与实际结果 | 结论 |
| --- | --- | --- |
| E2E-MSG-001 · T01 主动 | seq 1–6；R1 只添加，`completed/added`；R2 编辑、R3 选回均完成。仅新增一个用户节点；A/0 与 B/1 同节点、不同消息，选中 0→1→0，B 保留，无助手回复。 | PASS |
| E2E-RUN-001 · T01 被动 | seq 7–21；用户在 Android 界面手动短问，U1 无调试 requestId，单次 `provider_call`，`generation_saved` 后 `turn.completed`。用户观察和回读均为新增一问一答，回复 `COMPLETED`；独立回读确认 A 仍选中，B 未选。 | PASS |
| E2E-CTX-003 · T03 主动 | R4 保护 P，`bodyPinned=false→true`；R5 与 U2 通过 seq 5 关联，seq 12 一次 `provider_call`，seq 17 完成。`view=request` 同轮，P 同时在 `messages` 和 `projection` 中，`ORIGINAL:PINNED`、非排除，4 条输入、无前缀遗漏。预估 1,680 / 995,904 tokens、6,062 字节（`bodyLimit=Long.MAX_VALUE`）。R6 用新版本解除，复读 P 为 `bodyPinned=false`。 | PASS |

**收口**：PASS 3 / FAIL 0 / BLOCKED 0 / INCONCLUSIVE 0。6 次动作均确认完成；目标短生成 2/2（用户一次、调试一次），未重发、无目标工具调用，实际金额未知。两目标均回到 idle、队列 0、无待审。保留测试分支及问答，不代替用户删除样本或撤销授权。只证明已测业务与请求投影，不证明物理落盘或 HTTP 字节。扩展卡未跑，后续按对应阶段另验。

**下一步**：关闭 00，仅移交 01A.1。下一会话先列出 DataStore 首次加载前所有写入口并写失败用例；本次未修改生产代码。
