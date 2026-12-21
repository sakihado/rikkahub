# Phase 03 · 工具执行权、审批、归档与工作区

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[02 执行内核](phase-02-turn-engine.md) · 下游：[04 ACP](phase-04-acp-backend.md)、[05 请求编译](phase-05-prompt-compiler.md)

**当前批次：03A · 等待 02 验收。** 03A、03B 是必选交付；03C 只在证明能简化真实工具时扩展。交接时明确 03C 已交付和暂缓部分，不阻塞 04。

## 1. 范围与源码入口

目标：新增一种工具只需声明一次身份和能力，执行前按真实参数判断权限，输出归档随会话生灭。本阶段**保持串行**。不接真实远端、不加子代理、不删除旧工具、不把所有工具一次性迁往新 DSL。

- `ai/src/main/java/me/rerere/ai/`：`core/Tool.kt`（`InputSchema.Obj`、`needsApproval`、`isReadOnly`）、`ui/UIMessagePart.kt`、`agent/AgentLoop.kt`。找全 `isExecuted`、`isPending`、断点续跑与工具派发条件。
- App 包根 `app/src/main/java/me/rerere/rikkahub/`：`data/ai/tools/ChatToolFactory.kt`、`WorkspaceTools.kt`、`local/{LocalTools,LocalToolOption,AndroidShellTool,AskUserTool,DebugTools}.kt`、`data/ai/mcp/`、`hostshell/ShellPolicyEngine.kt`、`data/model/Assistant.kt`、`ConversationConfig.kt`。
- `data/ai/history/{HistoryArchive,ToolOutputStore,ConversationHistoryReader}.kt`、`data/repository/{ConversationRepository,WorkspaceRepository}.kt`、`data/ai/transformers/WorkspaceReminderTransformer.kt`、`service/BackgroundShellManager.kt`。工作区模块从 `workspace/src/main/java/me/rerere/workspace/WorkspaceBackend.kt` 追到 LOCAL 与 SSH 实现。
- 设置和展示：`ui/pages/assistant/detail/AssistantLocalToolPage.kt`、`ui/components/message/tools/`、`web/dto/WebDto.kt`、`web-ui/app/types/` 及实际工具卡片。先核对 Web 已有设置能力，不为对齐界面而扩张管理权限。

## 2. 03A · 注册、归属和实时门控

### 配置与注册（MUST）

用现有 `@SerialName` 作为稳定配置 ID，区分开关 ID、发给模型的工具名和一次调用的 `toolCallId`。SHOULD：从 `ChatToolFactory` 提取轻量 `ToolRegistry`，统一启用、组装、说明与界面发现。工具名冲突必须可诊断；保留 MCP 动态 Schema、搜索能力和会话实际配置，不能另造一套工具列表。

`enabledTools: Set<String>` 是目标内存语义。兼容旧 `localTools: [{"type":"time_info"}]` 和字符串数组，定义旧/新字段同时出现时的优先级，显式空集合不得被默认工具覆盖。首选先双读、保留兼容写法；切换写格式前验证备份恢复和回退。未知 ID 不授予能力；读旧 `javascript_engine`、`screen_time`、`calendar` 时按当时注册情况处理。设置页与执行侧读同一份可用性。

### 所有权是第一道检查（MUST）

| Owner | 执行权 | 审批与恢复 |
| --- | --- | --- |
| `RIKKAHUB_LOCAL` | 仅当前本地工具表内的实现 | 既有动态策略与同步副作用屏障；未知结果需新决定 |
| `ACP_REMOTE_AGENT` | 外部进程；本地永不按同名工具派发 | 仅转发活跃的协议权限请求，状态更新与回放无执行权 |
| `ACP_CLIENT_BRIDGE` | 已协商且允许的客户端能力 | 独立验证来源、工作区与参数，不继承对远端工具的批准 |
| `SUBAGENT` | 受父作用域、角色与预算共同限制 | 不递归，不访问跨会话诊断；06 再实现实际子执行 |

将所有者作为 `UIMessagePart.Tool` 兼容字段或确定性元数据保存到消息、归档视图与 DTO。历史无字段的既有本地消息仍可读；只有来源可信、符合旧本地恢复条件时才进入本地路径。未知新值、来源冲突、导入的授权卡或远端回放均不能降级成本地 `Auto`。撤销/重试/断点/审批恢复也要检查，不只是执行按钮。

### ToolTraits 与 ApprovalGate（语义 MUST，类型 SHOULD）

- `ToolTraits` 描述只读性、`SideEffectScope`（NONE / WORKSPACE / HOST / DEVICE / NETWORK）、跨会话能力、`ToolArchivePolicy` 和 `staticInstructions`。不确定的工具默认不可并发；`readOnly` 不等于已授权。逐步把不变说明从依赖历史的 `systemPrompt(model, messages)` 移出。
- `ApprovalEvaluator(args, ToolGateContext) → ApprovalGate` 在调用时按解析后的路径、命令、当前挂载、宿主授权、会话和来源求值。拒绝非法/越界请求或按既有策略要求确认，不能把绝对禁止包装为“可授权”。等待期间作用域、路径或参数变化必须重新验证，不能复用旧决定。用 `workspace_write_file` 的实际目标和 `ShellApprovalStore` 的命令匹配验证。
- `Proceed` 只表示此调用无需新审批；`Confirm` 携带范围键、风险说明、是否可在本会话记住及能否远端批准。`InteractiveQuestion` 对应 `ask_user → Answered`；`LocalLeaseProposal` 仅本机卡片或有效连续租约，普通 Web `/tool-approval` 永不放行。门控不可替代执行前的路径与权限复查。
- 保留整批等待审批、拒绝/回答不运行工具、每个结果各自 checkpoint、写前 `outcomeUnknown` 和取消传播。用一条普通工具、一条动态路径/命令工具及一个 MCP 实例验证，不另建第二套循环。

## 3. 03B · 工作区快照与统一归档

**MUST**：持久 `WorkspaceBinding` 记录 workspace ID 与宿主授权意图；有效授权以当下检查为准。切换工作区时延续清空旧 cwd 和 hostAccess 的规则。瞬态 `WorkspaceSnapshot` 可含 `WorkspaceType`、`WorkspaceCapabilities`、有效 cwd、shell/distro、`WorkspaceMount` 及读写规则、授权态、`WorkspaceInstructions` 来源/内容哈希。供 05 区分静态契约和动态尾部；04 用作启动环境与绑定指纹；06 只能收窄。

复用现有 LOCAL/SSH 分支与 `RemoteEnvironmentCache`。LOCAL 保留既有 AGENTS.md 来源次序、大小限制和去重；基线 SSH 不读取指令文件，不在重构中偷偷扩大远程读取。按工作区/连接身份隔离探测结果，超时、离线、换主机、撤权不得复用失效权限。后台命令继续有可取消句柄、归属和 Notice 投递，显式移交后不能被误当悬挂前台命令。

大输出统一 `HistoryArchive → ToolOutputStore`。替换 `AndroidShellTool` 私写 `/tool_outputs/android_shell_*.txt` 的截断路径；先确认完整结果可归档，再显示摘要与回读引用。失败要可见，不得返回不存在的档案。持久目录继续为 `filesDir/conversation_tool_archives/{conversationId}/{archiveId}.txt`。`insertFork` 复制实际引用，`deleteConversation` 与 01 的 GC 协同处理，原会话与副本互不依赖；同节点删分支也要核对引用。

## 4. 03C · 降低工具开发成本（MAY）

- 以带 `@SerialInfo` 的 `@ToolParam`、`typedTool<Args>` 和 `SerialDescriptor` 试迁移代表性工具。覆盖基础类型、枚举、嵌套对象/列表、默认值与可空性。推导 `required` 时要区分允许 null 与字段可缺失；与真实解码器和 Provider Schema 都对照。非法参数给出字段路径与修复提示，零副作用。保留 `rawTool` 承接 MCP，避免自研第二套序列化系统。
- `ToolView`：① `summarizeInput(rawArgsJson): ToolSummary` 容忍半截 JSON，输出 `ToolIconKey`、标题和短摘要，不将预览当执行参数；② 通用载荷 `Terminal`、`UnifiedDiff`、`CodeExcerpt`、`Citations`、`SubagentTranscript`，双端按实际使用逐类实现，未知类型回退为可读文本；③ `CustomToolUISlot` 仅给提问、本机租约、记忆跳转、图表等交互。视图不可携带隐式授权。
- 对比新增同类工具前后的修改入口、重复 Schema 和测试成本。若没有减少维护点，保留现有实现与统一注册，不全迁。产品范围变化交由维护者确认。

## 5. 验收、回滚与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **03A 必验**：[E2E-TOOL-001](acceptance.md#e2e-tool-001)。先核实目标实际可用工具，再在权限边界两侧验证；委派生成会过滤诊断工具，验普通工具清单应另看用户入口。远端同名零执行、门控复查由独立测试证明。
- **03B 必验**：[E2E-ARC-001](acceptance.md#e2e-arc-001)，分叉后由用户另授读取权；重启路径有改动再加 [E2E-DATA-001](acceptance.md#e2e-data-001)。归档文件位置、GC、挂载安全和后台进程停止保留真实环境验证。
- **03C 若启用**：通用渲染器切换时加 [E2E-WEB-001](acceptance.md#e2e-web-001)，并由用户对照工具卡片；不能把可读输出当成视觉验收。

### 独立检查与收口

- [ ] 旧/新设置、空集合、未知 ID、同名冲突、历史工具重开；远端同名调用即使未执行、断点恢复或收到普通审批，本地执行计数仍为零。
- [ ] 覆盖只读挂载、路径边界、宿主命令记忆范围、切工作区撤权、等待中改参、跨会话卡片拒绝远程批准。状态变化不得绕过复查。
- [ ] 大输出可回读、搜索、分叉后删任一方，归档失败和取消有明确结果。LOCAL/SSH 隔离、探测缓存失效、后台取消与 Notice 用合适环境验证。若实施 03C，附 Schema、非法参数和双端降级测试。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*ToolOutputStoreTest' --tests '*ConversationForkTest' --tests '*WorkspaceReminderTransformerTest'
./tools/fast-check.sh :workspace:test
./tools/fast-check.sh pre-push --with-web
```

按总纲纳入新增用例，宿主进程树相关测试查 CI。回退按视图/DSL → 运行时适配 → 注册切换逆序，保留读兼容、归属拒绝规则和归档可读性；不得让旧实现误执行已保存的远端工具。

### 最新交接

- 最近完成 / 提交：无。实际偏差和测试证据：尚无。
- 待确认：03C 的试迁移收益和实施范围；不是 04 的启动条件。
- 下一步：从 02 的实际后端入口追踪所有本地派发点，用远端同名工具的零执行测试开始 03A。
