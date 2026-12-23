# Phase 03 · 工具执行所有权、审批收拢、归档统一与工作区工具打磨

[返回总纲](../architecture-refactoring-plan.md) · 前置：[02 双速会话与服务拆解](phase-02-turn-engine.md) · 下游：[04 确定性请求编译与去 RP](phase-04-prompt-compiler.md)

**03A–03C 已与 Phase 04 通过节点 3 真机合验。** 本阶段一次性收口工具与工作区层：**用 `ToolExecutionOwner` 焊死本地与远端工具执行边界、将散落审批收拢为单一轻量门控、统一大输出 `ToolOutputStore` 归档，并打磨 `workspace_read_file / workspace_edit_file` 核心读写体验**。保持串行执行与现有 `Assistant.localTools` 落盘格式不变。

## 1. 范围与源码入口

- `:ai` 模块：`core/Tool.kt`（`needsApproval`、`isReadOnly`）、`ui/UIMessagePart.kt`、`agent/AgentLoop.kt`（核查所有 `isExecuted`、`isPending`、断点续跑与工具派发入口）。
- `:app` 模块：`data/ai/tools/{ChatToolFactory,WorkspaceTools,TextReplacers}.kt`、`ui/components/message/tools/WorkspaceToolUIs.kt`、`data/ai/tools/local/{LocalTools,AndroidShellTool,AskUserTool,DebugTools}.kt`、`data/ai/mcp/`、`hostshell/ShellPolicyEngine.kt`、`data/ai/history/{HistoryArchive,ToolOutputStore,ConversationHistoryReader}.kt`、`data/ai/transformers/WorkspaceReminderTransformer.kt`、`service/BackgroundShellManager.kt`。
- `:workspace` 模块：`WorkspaceBackend.kt`、`LocalWorkspaceBackend.kt` 及 SSH 实现。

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

### 03C · 工作区核心读写与编辑工具打磨（不新增工具名、不造 DSL）

1. **`workspace_read_file` 按行分页与防 32KB JSON 截断**：
   - 新增可选 1-based `offset`（起始行，默认 `1`）与 `limit`（最大读取行数）；大文件或单次 JSON 结果将超 `HistoryArchive` 32KB 阈值时自动按安全行预算截断窗口，**杜绝返回 JSON 被 `HistoryArchive` 硬截成 4KB 非法残片**。
   - **UI 与编辑兼容**：继续返回 JSON 对象且 `"text"` 字段保持**无行号前缀的干净源码切片**（兼容 `ReadFileToolUI` 语法高亮预览并方便模型原样复制 `old_text`），顶层附带 `path`、`startLine`、`endLine`、`totalLines`、`hasMore` 及 `nextOffset`（有剩余行时）；图片读取保持原样。
2. **`workspace_edit_file` 批量原子 `edits` 与 `BlockAnchorReplacer` 防误改**：
   - 兼容原有单对 `old_text / new_text` 入参的同时，支持可选 `edits: [{old_text, new_text, replace_all?}, ...]` 数组：在内存中按序完成全部匹配替换，**任一项失败整次调用报错且零写盘**；全部成功后一次性写盘并产出单份完整 `DiffMetadata`（同步兼容 `EditFileToolUI` 未执行审批态对 `edits` 的预览 Diff 渲染）。
   - 为 `BlockAnchorReplacer` 增加中间行内容相似度门槛（`>= 0.5`），防止仅首尾行和总行数碰巧相等时静默改错代码块。
3. **本地 `/workspace` 普通文件宿主机直写快速路径**：
   - `LocalWorkspaceBackend.writeAbsoluteText` 对落在 `/workspace`（`filesDir(root)`）且宿主机路径链不含符号链接的普通文件，直接走宿主机侧同目录临时文件原子写入并返回 `WorkspaceFileEntry`（零 PRoot `/bin/bash` 启动开销）；含符号链接或落在 Rootfs 内部其他可写路径时回退既有 PRoot shell 写入。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [x] 03A：本地工具派发链入口以 `ToolExecutionOwner` 为首道检查；零新增引用 GC、持久化清理日志或 `@ToolParam` DSL。
  - [x] 03B：`AndroidShellTool` 不再将容器 `/tool_outputs/` 当持久归档。
- **定量单测断言与本地集成门禁**：
  - [x] **远端同名零执行与存量兼容断言**：与本地已启用工具同名的 `ACP_REMOTE_AGENT` 及未知 owner 工具调用在初次派发、断点续跑、重试与审批恢复下本地执行计数恒 `== 0`；缺省 owner 的旧消息 JSON 加载与恢复正常。
  - [x] **门控安全断言**：路径越界直接拒绝不弹审批卡；切换工作区后旧宿主授权失效；跨会话诊断提案经 Web `/tool-approval` `100%` 被拒绝。
  - [x] **统一归档断言**：`AndroidShellTool` 超长输出经 `ToolOutputStore` 归档可分页回读且分叉独立。
  - [x] **读写编辑打磨断言**：① 读取 2,000 行（>60KB）大源码文件时，`workspace_read_file` 返回合法完整 JSON（不被 `HistoryArchive` 截断）、`"text"` 无行号污染且 `nextOffset` 翻页拼接等于全文；② `workspace_edit_file` 传入 3 项 `edits` 且第 3 项不匹配时磁盘原文件字节零变化，全部匹配时 `writeAbsoluteText` 仅调用 `1` 次；`BlockAnchorReplacer` 对首尾行相同但中间完全无关的同长度块匹配数 `== 0`；③ 本地 `/workspace` 普通文件直写路径下 `WorkspaceShellRunner` 调用计数 `== 0`，遇到符号链接时正常回退 shellRunner。
  - [x] `./tools/fast-check.sh ai`、`./tools/fast-check.sh :workspace:test` 与 `./tools/fast-check.sh pre-push`（触及 DTO 则加 `--with-web`）全绿。
- [x] **里程碑真机验收**：与 Phase 04 合并通过节点 3，见 [合验证据](phase-04-prompt-compiler.md#最新交接)。

### 最新交接

- **当前状态**：03A–03C 代码门禁通过，节点 3 合验 PASS（Release `2e3c09b6`，Run `51231826328`）。
- **边界**：保留本地所有权、审批和写前屏障。`WorkspaceEnvironmentSnapshot` 仅瞬态使用，SSH 不读 AGENTS；Android Shell 大输出沿用会话归档及分叉复制。
- **读写**：按完整 JSON 的 UTF-8 大小分页，`text` 保留原始换行；单行超预算返回明确错误，不拆行或静默跳过。图片及 8 MiB 读入上限不变。
- **编辑**：单对替换与 `edits` 二选一；按序内存匹配，全部成功才写一次。锚点要求至少半数有效中间行同位匹配；普通 `/workspace` 文件同目录原子发布，软链、嵌套挂载走原 Shell。
- **门禁**：`fast-check ai`、`:workspace:test`、无筛选 `pre-push` 全绿，JUnit 797 项、零失败或跳过；检查脚本测试 27 项通过。
- **合验**：`E2E-TOOL-001` 本机允许后执行一次、拒绝后零执行；`E2E-CTX-003` PASS。详见 [节点 3 交接](phase-04-prompt-compiler.md#最新交接)，后续按总纲入口推进。
