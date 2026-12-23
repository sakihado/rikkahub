# RikkaHub 执行基座重构总纲 · 直通精简版

**独立主线**：`sakihado/rikkahub` · `main`　**编制基线**：`799193b7`　**首读文件**：本文

> **当前入口 → [Phase 06 · ACP 外部 Agent 垂直接入](refactoring/phase-06-acp-backend.md)**，节点 4 的 [Web 重连](refactoring/phase-05-web-sse.md#最新交接)与普通模型对话已通过真机验收。按维护者要求，待正式接入外部 CLI 后再按[最新交接](refactoring/phase-06-acp-backend.md#最新交接)补验 `E2E-ACP-001`，节点 4 尚未关闭。Phase 03/04 已通过节点 3 真机合验，见 [Phase 04 最新交接](refactoring/phase-04-prompt-compiler.md#最新交接)。重构前行为基线见 [Phase 00](refactoring/phase-00-baseline.md#最新交接)。

本文、六份有效施工单（01–06，另留已封板的 00 基线）与 [运行时验收手册](refactoring/acceptance.md) 构成唯一有效方案。**单次会话开工只读本文、当前施工单与相关真实源码**，到达里程碑验收节点时再读验收手册指定卡片。

## 1. 核心目标与工程尺度

本次重构服务于一个明确目标：**清理历史死代码与旧 RP 包袱、物理拆解超大上帝文件（`ChatService.kt`）、理顺流式展示与持久化的双速执行内核，大幅降低后续 AI Agent 开发与维护时的理解成本和 Token 消耗。**

- **客户端定位与工程尺度**：RikkaHub 是有完整备份兜底的个人/小规模客户端。
  - **必保底线（MUST）**：历史会话与分支可读、不静默清空配置或数据库、权限与工具归属隔离、密钥不经 Web 接口出境、真实副作用执行前先完成同步持久化屏障（屏障失败零执行、中断重启不自动重放）。
  - **局部异常从简**：面对局部旧数据损坏、外部 Agent 断连或状态不一致，一律采用**保留原件、局部跳过或失效重建**；**严禁为清理、索引、缓存、对账新增独立持久化日志、辅助数据库表或跨进程补偿状态机**。
- **稳定外壳（不推倒重来）**：
  1. 保持 `Conversation → MessageNode(selectIndex) → UIMessage → UIMessagePart`（`ConversationEntity.nodes = "[]"`，节点表为消息存储）及全部思考签名/密文、工具批次、`committedPartCount`、`outcomeUnknown`、`usage/lastUsage` 兼容，不拆消息表。
  2. 保持 `ContextProjection` / `context_state`（工具 checkpoint、上下文 handoff、Web `commitSeq` 三者独立）、会话池引用计数与 `ChatDraftManager` 草稿移交不变。
  3. 保持五大 Provider 传输与反代兼容层不变；保持 `filesDir/{conversation_tool_archives,upload,skills,workspaces,media_creation}` 持久路径契约不变（容器内 `/tool_outputs/` 仅为临时路径）。

## 2. 五条执行不变量与四条红线（MUST）

| 不变量 | 核心契约 |
| --- | --- |
| **A · 单一权威** | 已加载的 `ConversationSession` 是产品层唯一内存真相；只在最新内存态上做变换，禁止拿旧快照或远端镜像整份覆写。 |
| **B · 单一提交路径** | Backend 只产出结构化事件，绝不直接改 `Conversation` 或写 Room；Provider 与工具不得绕过宿主提交会话。 |
| **C · 明确工具所有者** | 严格区分 `RIKKAHUB_LOCAL`、`ACP_REMOTE_AGENT`、`ACP_CLIENT_BRIDGE`、`SUBAGENT`；非本地所有者在本地执行率恒为零。 |
| **D · 预览隔离** | 流式输出只更新瞬态 `preview`；普通 `flush`、元数据更新和空闲回收不得将 `preview` 混入持久树。 |
| **E · 生命周期与屏障** | 长任务绑定 `conversationId`、`incarnation`、`turnId`；副作用写前屏障失败不启动执行，旧任务迟到收尾不得污染后继轮次。 |

**四条工程红线**：
1. **配置先保原件**：修改或迁移前先向 `noBackupFilesDir/settings-snapshots/` 原子写入原始字节快照，整体解析失败进只读恢复页（01A 已落地）。
2. **QuickJS 模块边界**：删除 `:app` 的 `JavascriptTool` 时，必须保留 `:common`（`QuickJSFetch`）与 `:search`（`CustomJsSearchService`）的 QuickJS 依赖。
3. **序列化向后兼容**：`JsonInstant` 与 `:ai` 保持 `ignoreUnknownKeys = true`；清退旧 RP 界面时保留底层模型与数据库空壳字段，确保历史备份与旧库零迁移报错。
4. **Room 历史不可删改**：保留 `1.json`..`37.json` 全部历史 Schema；表结构变更递增版本号，提交新 Schema JSON、`AutoMigrationSpec` 与真实 SQLite 迁移测试。

## 3. 目标执行路径

```text
Android / Web / 语音 / 跨会话协调器(CrossSessionCoordinator)
        │
ConversationFacade ──→ ConversationSessionManager（会话池与动作调度）
                              │
                      TurnEngine（每轮单一宿主，外部挂接生成后协调器）
                        ├─ LocalModelBackendAdapter → AgentLoop → 现有 Providers
                        └─ AcpBackend → stdio JSON-RPC → 外部 Agent CLI
                              │ 产出同一族结构化 TurnEvent
                              ▼
             顺序归约 → ConversationSession ┬─ preview（仅流式展示 / Web 快通道）
                                            └─ committed → saveDelta → commitSeq 通知
```

## 4. 六步直通路线图与真机验收节点（阶段状态只在此表登记）

按顺序单线直通推进，**同一核心模块只开一次刀，不留二进宫**。中间代码批次免装机，全流程仅在 **4 个里程碑节点**打包执行自动调试真机验收：

| 阶段与施工单 | 核心交付内容 | 真机验收节点 | 状态 |
| --- | --- | --- | --- |
| [00 · 基线与门禁](refactoring/phase-00-baseline.md) | 默认测试门禁、五类请求黄金样本、A1–A8 轨迹、00C 真机基线 | 00C 基线已建 | 已验收 |
| [01 · 安全、持久化、Web 脱敏与清场](refactoring/phase-01-safety-persistence.md) | 01A/01B（已封板）+ 01C Web 白名单脱敏 + 01D 叶节点死代码/旧表/多语言清场 | **节点 1**（升级 + `E2E-MSG-001` + Web 烟雾） | 已验收 |
| [02 · 双速会话、TurnEngine 与服务拆解](refactoring/phase-02-turn-engine.md) | `committed/preview` 分离、`TurnEngine`、门面收拢、`ChatService` 拆出协调器压至 ≤900 行 | **节点 2**（协调器自证 + `E2E-RUN-001/002`） | 已验收 |
| [03 · 工具执行权、审批收拢与工作区工具](refactoring/phase-03-tool-workspace-runtime.md) | `ToolExecutionOwner` 拦截、审批收拢、工作区快照、`ToolOutputStore` 复用与读写编辑工具打磨 | 并入节点 3 | 已验收 |
| [04 · 确定性请求编译与旧 RP 清退](refactoring/phase-04-prompt-compiler.md) | 拔除 4 类旧 RP 改写链并删 RP UI、System 8 变量、确定性全量编译与附件内存去重 | **节点 3**（`E2E-TOOL-001` + `E2E-CTX-003`） | 已验收 |
| [05 · 双速 Web SSE](refactoring/phase-05-web-sse.md) | 40ms `message_preview` 快通道 + `node_commit` 慢通道（序号不连续即回退 `snapshot`） | 并入节点 4 | `E2E-WEB-001` 已通过，待节点 4 合验收尾 |
| [06 · ACP 外部 Agent 垂直接入](refactoring/phase-06-acp-backend.md) | 双向 stdio 传输、工具镜像与权限响应、`session/load` 朴素恢复（不一致即失效重建） | **节点 4**（`E2E-WEB-001` + `E2E-ACP-001`） | 代码门禁通过，`E2E-ACP-001` 暂缓 |

## 5. 明确不做（Out of Scope · 严禁自行启动）

以下项目已确认移出重构范围，任何会话不得自行启动或预留复杂扩展架子：
- **不做凭据物理拆库（Vault）与 Backup v2 双格式迁移**：Web 泄漏由 01C 白名单脱敏闭环，持久化与备份保持现有单配置架构。
- **不做产品级子代理（`SubagentRuntime`）与只读工具并发批调度**：保持现有记忆整理路径与串行工具执行。
- **不做重型派生与生成设施**：不做 `@ToolParam` / `typedTool` DSL 与 `ToolView` 迁移、不做磁盘附件派生缓存、不做跨轮 `PromptEpoch` 增量前缀状态机、不做 Kotlin→TS 类型生成器、不再扩写任何文件/归档引用 GC。

## 6. 施工、三道门禁与跨会话交接纪律

**一个会话最多推进一个 Phase（可分多个可独立回退的提交批次）**；单主线模型亲自读、改、验，不派写代码子代理。遵循 [仓库规范](../AGENTS.md) 与 [交付规则](../tools/FAST_CHECK.md#ci-and-delivery)。

1. **三道刚性验收门禁**（每份施工单以此为准，缺一不可）：
   - **结构与瘦身静态指标**：用明确的物理拆解指标、`wc -l` 行数上限与 `rg` 零残留检查防止“只套新壳不拆旧码”。
   - **定量单测断言 + 本地集成门禁**：施工单列出的定量 JUnit 断言必须实跑命中，且批次收口通过无筛选 `./tools/fast-check.sh pre-push`（触及 Web 加 `--with-web`，触及工作区加 `:workspace:test`，触及资源加 `resources`）。纯文档改动只审 diff，不跑 Gradle。
   - **里程碑真机调试验收**：中间代码批次默认 `verify` 不打包；到达上述 **节点 1～4** 时标记 `[apk]` 打包，按 [运行时验收手册](refactoring/acceptance.md) 用自动调试会话跑通指定卡片后再切换总纲阶段状态与顶部入口。
2. **极简交接（≤20 行）**：施工单末尾 `### 最新交接` 只保留当前状态、关键偏差与下一步具体动作（严格控制在 20 行以内），历史批次细节全部交给 `git log`，严禁累加流水账。

**新会话启动提示词（直接复制）：**

> 在 `main` 按 `docs/architecture-refactoring-plan.md` 当前入口和对应施工单的「最新交接」，推进当前阶段的最小可交付批次。严格遵守总纲不变量、Out of Scope 禁令与施工单三道验收门禁，不派写代码子代理。中间批次跑通 `fast-check` 直接推进，到达里程碑节点再打包做真机调试验收；收尾更新 20 行以内最新交接，不跨阶段。
