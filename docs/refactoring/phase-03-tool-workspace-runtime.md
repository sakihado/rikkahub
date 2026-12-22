# Phase 03 · 工具执行权、审批、归档与工作区

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[02 执行内核](phase-02-turn-engine.md) · 下游：[04 ACP](phase-04-acp-backend.md)、[05 请求编译](phase-05-prompt-compiler.md)

**当前批次：03A · 等待 02 验收。** 本阶段必做项收缩为 **`ToolExecutionOwner`（防止远端同名工具在本地误执行）与现有审批门控收拢**，以及 **03B 工作区快照与复用现有 `ToolOutputStore` 归档路径（严禁再扩写引用 GC）**；**03C（DSL / `ToolView` 迁移）默认跳过、按需选做**。

## 1. 范围与源码入口

目标：明确工具执行所有权、收拢现有动态审批检查、统一复用既有大输出归档路径。本阶段**保持串行**。不接真实远端、不加子代理、不删除旧工具、不做配置存储大迁移、不扩写任何文件/归档引用 GC。

- `ai/src/main/java/me/rerere/ai/`：`core/Tool.kt`（`InputSchema.Obj`、`needsApproval`、`isReadOnly`）、`ui/UIMessagePart.kt`、`agent/AgentLoop.kt`。找全 `isExecuted`、`isPending`、断点续跑与工具派发条件。
- App 包根 `app/src/main/java/me/rerere/rikkahub/`：`data/ai/tools/ChatToolFactory.kt`、`WorkspaceTools.kt`、`local/{LocalTools,LocalToolOption,AndroidShellTool,AskUserTool,DebugTools}.kt`、`data/ai/mcp/`、`hostshell/ShellPolicyEngine.kt`、`data/model/Assistant.kt`、`ConversationConfig.kt`。
- `data/ai/history/{HistoryArchive,ToolOutputStore,ConversationHistoryReader}.kt`、`data/repository/{ConversationRepository,WorkspaceRepository}.kt`、`data/ai/transformers/WorkspaceReminderTransformer.kt`、`service/BackgroundShellManager.kt`。工作区模块从 `workspace/src/main/java/me/rerere/workspace/WorkspaceBackend.kt` 追到 LOCAL 与 SSH 实现。
- 设置和展示：`ui/pages/assistant/detail/AssistantLocalToolPage.kt`、`ui/components/message/tools/`、`web/dto/WebDto.kt`、`web-ui/app/types/` 及实际工具卡片。先核对 Web 已有设置能力，不为对齐界面而扩张管理权限。

## 2. 03A · 工具所有权与现有审批收拢

### 轻量组装与配置兼容（SHOULD）

保持现有 `@SerialName` 与 `Assistant.localTools` 逐项容错持久化格式不变，**不强制在本阶段做 `enabledTools: Set<String>` 的落盘格式迁移或双写切换**。可从 `ChatToolFactory` 轻量整理工具组装入口，区分配置开关 ID、发给模型的工具名与单次调用的 `toolCallId`，保留 MCP 动态 Schema、搜索与会话级配置，未知 ID 不授予能力。

### `ToolExecutionOwner` 是第一道检查（MUST · 核心必做）

| Owner | 执行权 | 审批与恢复 |
| --- | --- | --- |
| `RIKKAHUB_LOCAL` | 仅当前本地工具表内的实现 | 既有动态策略与同步副作用屏障；未知结果需新决定 |
| `ACP_REMOTE_AGENT` | 外部进程；本地永不按同名工具派发 | 仅转发活跃的协议权限请求，状态更新与回放无执行权 |
| `ACP_CLIENT_BRIDGE` | 已协商且允许的客户端能力 | 独立验证来源、工作区与参数，不继承对远端工具的批准 |
| `SUBAGENT` | 受父作用域、角色与预算共同限制 | 不递归，不访问跨会话诊断；06 再实现实际子执行 |

将所有者作为 `UIMessagePart.Tool` 兼容字段或确定性元数据保存到消息、归档视图与 DTO。历史无字段的既有本地消息仍可读；只有来源可信、符合旧本地恢复条件时才进入本地路径。未知新值、来源冲突、导入的授权卡或远端回放均不能降级成本地 `Auto`。撤销/重试/断点/审批恢复也要检查，不只是执行按钮。

### 现有审批收拢（MUST · 不另造重型框架）

- 收拢现有 `needsApproval`、`ShellPolicyEngine`、工作区挂载路径检查、`ask_user` 与跨会话诊断提案的判定入口（如轻量 `ApprovalGate`），不在既有机制外叠床架屋。调用时按实际参数、当前挂载与宿主授权求值；绝对越界直接拒绝，不包装为“可授权”。
- 保持 `ask_user → Answered` 交互语义，以及跨会话诊断提案仅限本机卡片或有效连续租约（普通 Web `/tool-approval` 永不放行）的既有安全边界。
- 保持整批等待审批、拒绝不运行工具、写前 `outcomeUnknown` 屏障与取消传播，不另建第二套执行循环。

## 3. 03B · 工作区快照与既有 `ToolOutputStore` 归档复用

- **工作区环境快照（SHOULD）**：保留现有 `ConversationConfig` 工作区绑定与切换清空旧 cwd / `hostAccess` 规则；复用现有 LOCAL/SSH 分支与 `RemoteEnvironmentCache` 提取轻量瞬态环境信息（供 04 作为启动/绑定指纹、供 05 区分静态说明与动态尾部）。基线 SSH 不扩大远程指令文件读取；后台命令保持既有句柄与 Notice 投递。
- **归档仅复用既有路径，严禁扩写引用 GC（MUST）**：大输出归档仅复用现有 `HistoryArchive → ToolOutputStore` 路径（例如将 `AndroidShellTool` 私写 `/tool_outputs/android_shell_*.txt` 的大输出统一改为复用 `ToolOutputStore`，落入 `filesDir/conversation_tool_archives/{conversationId}/{archiveId}.txt`）。分叉与删除直接沿用 01B 现有逻辑，**明确禁止在本阶段新增或扩写任何引用 GC、持久化清理日志、数据库引用扫描或跨进程补偿机制**（触及总纲 §0 复杂度熔断线即停）。

## 4. 03C · 降低工具开发成本（默认跳过 · 按需选做 / MAY）

> **默认跳过声明**：03C（`@ToolParam` / `typedTool` DSL 与 `ToolView` 通用载荷迁移）**默认跳过**，不纳入 Phase 03 必做范围与阶段收口条件，亦不阻塞 04/05/07。仅在后续确需批量新增工具且维护者明确要求时才按需单点启用。

- 以带 `@SerialInfo` 的 `@ToolParam`、`typedTool<Args>` 和 `SerialDescriptor` 试迁移代表性工具。覆盖基础类型、枚举、嵌套对象/列表、默认值与可空性。推导 `required` 时要区分允许 null 与字段可缺失；与真实解码器和 Provider Schema 都对照。非法参数给出字段路径与修复提示，零副作用。保留 `rawTool` 承接 MCP，避免自研第二套序列化系统。
- `ToolView`：① `summarizeInput(rawArgsJson): ToolSummary` 容忍半截 JSON，输出 `ToolIconKey`、标题和短摘要，不将预览当执行参数；② 通用载荷 `Terminal`、`UnifiedDiff`、`CodeExcerpt`、`Citations`、`SubagentTranscript`，双端按实际使用逐类实现，未知类型回退为可读文本；③ `CustomToolUISlot` 仅给提问、本机租约、记忆跳转、图表等交互。视图不可携带隐式授权。
- 对比新增同类工具前后的修改入口、重复 Schema 和测试成本。若没有减少维护点，保留现有实现与统一注册，不全迁。产品范围变化交由维护者确认。

## 5. 验收、回滚与交接

### 阶段收口真机抽检 · [抽检手册](acceptance.md)

- **中间子批次免真机门禁**：03A 与 03B 开发期间通过本地 `fast-check` 验证即可连续推进。
- **Phase 03 收口抽检**：阶段收口时抽跑 1 张核心卡 [E2E-TOOL-001](acceptance.md#e2e-tool-001)（确认真实工具审批允许/拒绝行为无退化）即可；远端同名工具零本地执行与 `ToolOutputStore` 归档回读由 L2 确定性单测证明，不再要求真机跑分叉/GC 专项。03C 默认跳过无需装机验证。

### 独立检查与收口

- [ ] `ToolExecutionOwner` 拦截生效：历史无字段旧消息正常兼容；`ACP_REMOTE_AGENT` 等非本地所有者调用即使同名、处于未执行/断点恢复或收到普通审批，本地执行计数仍恒为零。
- [ ] 现有审批收拢无退化：路径越界、宿主命令审批、切工作区撤权及跨会话卡片拒绝 Web 远程批准均保持有效。
- [ ] 03B 大输出复用 `ToolOutputStore` 可正常归档与回读，且**零新增引用 GC / 零新增持久化清理日志代码**。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*ToolOutputStoreTest' --tests '*ConversationForkTest' --tests '*WorkspaceReminderTransformerTest'
./tools/fast-check.sh :workspace:test
./tools/fast-check.sh pre-push
```

（若触及 `web-ui` 类型或 DTO 再改用 `pre-push --with-web`。）回退时必须保留 `ToolExecutionOwner` 远端工具拒绝本地执行的保护。

### 最新交接

- 最近完成 / 提交：无。
- 范围裁定：必做项已收缩为 `ToolExecutionOwner` + 现有审批收拢 + 03B 复用 `ToolOutputStore`（严禁扩写引用 GC）；03C 默认跳过。
- 下一步：从 02 的实际执行入口梳理本地工具派发点，先写远端同名工具零本地执行的单测推进 03A。
