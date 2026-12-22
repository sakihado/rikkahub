# Phase 03 · 工具执行所有权、审批收拢与归档统一

[返回总纲](../architecture-refactoring-plan.md) · 前置：[02 双速会话与服务拆解](phase-02-turn-engine.md) · 下游：[04 确定性请求编译与去 RP](phase-04-prompt-compiler.md)

**下一批：03A · Phase 02 已验收，本阶段待开工。** 本阶段聚焦三件事：**用 `ToolExecutionOwner` 焊死本地与远端工具执行边界、将散落的动态审批检查收拢为单一轻量门控、把私写临时文件的大输出统一复用到既有 `ToolOutputStore`**。保持串行执行与现有 `Assistant.localTools` 落盘格式不变。

## 1. 范围与源码入口

- `:ai` 模块：`core/Tool.kt`（`needsApproval`、`isReadOnly`）、`ui/UIMessagePart.kt`、`agent/AgentLoop.kt`（核查所有 `isExecuted`、`isPending`、断点续跑与工具派发入口）。
- `:app` 模块：`data/ai/tools/{ChatToolFactory,WorkspaceTools}.kt`、`data/ai/tools/local/{LocalTools,AndroidShellTool,AskUserTool,DebugTools}.kt`、`data/ai/mcp/`、`hostshell/ShellPolicyEngine.kt`、`data/ai/history/{HistoryArchive,ToolOutputStore,ConversationHistoryReader}.kt`、`data/ai/transformers/WorkspaceReminderTransformer.kt`、`service/BackgroundShellManager.kt`。
- `:workspace` 模块：`WorkspaceBackend.kt` 及 LOCAL PRoot / SSH 实现。

## 2. 核心正向契约（MUST）

### 03A · `ToolExecutionOwner` 第一道拦截与审批收拢

1. **工具所有者显式化**：在 `UIMessagePart.Tool`（及对应 Web DTO / 归档视图）持久化向后兼容的所有者标识：
   - `RIKKAHUB_LOCAL`：唯一允许在本地工具表派发执行的所有者；历史无该字段的存量消息在满足既有本地恢复条件时默认兼容映射为此类。
   - `ACP_REMOTE_AGENT`：外部 Agent 自有工具镜像，**即使与本地工具同名、处于未执行/断点恢复或收到审批点击，本地工具表派发率恒为零**。
   - `ACP_CLIENT_BRIDGE`：外部 Agent 经协议明确请求桥接的客户端能力，独立校验协商范围、工作区与参数，绝不继承对远端工具的批准。
   - `SUBAGENT` / 未知枚举值：预留或未知来源，默认拒绝本地自动派发与降级执行。
2. **既有审批门控收拢（`ApprovalGate`，不造重型新框架）**：
   - 将现有 `Tool.needsApproval`、`ShellPolicyEngine`、工作区挂载路径越界检查、`ask_user` 交互（保持 `Answered` 语义）以及跨会话诊断提案（仅限本机卡片或有效连续内存租约，拒绝 Web `/tool-approval`）收拢到统一判定入口求值。
   - 绝对越界（如未授权宿主路径或跨工作区非法路径）直接返回拒绝结果，不包装成“可由用户点批准放行”的审批卡；保持整批等待审批与 Phase 02 的写前 `outcomeUnknown` 屏障。

### 03B · 工作区轻量快照与 `ToolOutputStore` 归档复用

1. **瞬态环境快照**：保留 `ConversationConfig` 工作区绑定及切换工作区时清空旧 `cwd` / `hostAccess` 的既有规则；复用 LOCAL/SSH 分支与 `RemoteEnvironmentCache` 提取轻量瞬态环境快照（供 Phase 04 分离静态说明与动态尾部、供 Phase 06 生成工作区绑定指纹），不扩大 SSH 远程文件读取范围，后台命令保持既有句柄与 `Notice` 投递。
2. **大输出统一复用 `ToolOutputStore`**：将 `AndroidShellTool` 等直接在临时目录私写 `/tool_outputs/android_shell_*.txt` 的大输出统一收归既有 `HistoryArchive → ToolOutputStore` 路径（落入 `filesDir/conversation_tool_archives/{conversationId}/{archiveId}.txt`）。分叉与删除直接沿用 01B 既有逻辑，**严禁新增或扩写任何引用 GC、数据库扫描或清理日志**。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [ ] 本地工具派发链入口以 `ToolExecutionOwner` 为首道检查；`AndroidShellTool` 不再将容器 `/tool_outputs/` 当持久归档；零新增引用 GC 或持久化清理日志代码。
- **定量单测断言与本地集成门禁**：
  - [ ] **远端同名零执行断言**：构造与本地已启用工具同名的 `ACP_REMOTE_AGENT` 及未知 owner 工具调用，分别覆盖初次派发、断点续跑、重试与审批恢复，断言本地工具函数执行计数恒 `== 0`。
  - [ ] **存量兼容断言**：历史缺省 owner 字段的旧消息 JSON 可正常加载、展示并按既有规则支持审批/断点恢复。
  - [ ] **门控安全断言**：工作区路径越界直接拒绝不弹审批卡；切换工作区后旧宿主授权失效；跨会话诊断提案经 Web `/tool-approval` 提交时 `100%` 被拒绝。
  - [ ] **统一归档断言**：`AndroidShellTool` 超长输出经 `ToolOutputStore` 归档后可按页完整回读且会话分叉独立可读；`./tools/fast-check.sh ai`、`./tools/fast-check.sh :workspace:test` 与 `./tools/fast-check.sh pre-push`（触及 DTO 则加 `--with-web`）全绿。
- **里程碑真机验收**：本阶段免独立打包，与 Phase 04 合并进入 **节点 3 真机调试验收**。

### 最新交接

- **当前状态**：Phase 02 节点 2 已验收；03A 待开工。
- **范围裁定**：原 `03C`（`@ToolParam` DSL 与 `ToolView` 迁移）已按总纲 Out of Scope 彻底移除；本阶段仅交付 `ToolExecutionOwner`、审批门控收拢、工作区快照与 `ToolOutputStore` 归档复用。
- **下一步**：从 Phase 02 定型的执行入口梳理本地工具全部派发点，先写非本地 owner 同名工具零执行单测推进 `03A`。
