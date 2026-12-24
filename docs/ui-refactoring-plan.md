# RikkaHub 原生前端与空间架构重构总纲 · 直通精简版

**独立主线**：`sakihado/rikkahub` · `main`　**编制基线**：`82d85366`　**首读文件**：本文

> **当前入口 → [Phase 05 · 高复杂度配置页与预设页收口](ui-refactoring/phase-05-settings-modernization.md)**（进行中 · 批次 2 待节点 B 真机验收）。[Phase 04](ui-refactoring/phase-04-chat-composer-and-panels.md#最新交接) 与 [Phase 03](ui-refactoring/phase-03-project-space-and-navigation.md#最新交接) 已通过本地门禁，真机验收并入节点 B。[Phase 02](ui-refactoring/phase-02-timeline-and-markdown-pipeline.md#最新交接) 已由维护者签收，并在 Phase 04 批次一并修复了扁平时间线分段气泡视觉连续性回归。执行基座契约见 [后端重构总纲](architecture-refactoring-plan.md)；真机量化与交互验收见 [前端运行时验收手册](ui-refactoring/acceptance-ui.md)。

本文、五份直通施工单（01–05）与 [前端运行时验收手册](ui-refactoring/acceptance-ui.md) 构成唯一有效的前端重构方案。**单次会话开工只读本文、当前施工单与相关真实源码**，到达里程碑节点时再读验收手册指定卡片。

## 1. 核心目标与工程尺度

本次重构建立在 `ConversationSession (committed + preview)` 双速后端基座之上，一次性解决三个核心问题：**消除复杂 Agent 长消息与多表格滚动的跨边界卡顿、理顺 `Project`（空间）与 `Assistant`（预设）错位的导航心智、收敛膨胀的千行级 UI 文件与不统一的视觉控件。**

- **直通无准备期**：内置全局渲染诊断（`debug_render`）与两组真机性能基线已就位（8 表 198 格消息单次测量 61～82 ms、7 表 183 格消息 33～35 ms，表格双阶段占 76%～92%），不设盘点式 Phase 00，首阶段直接落代码兑现收益。
- **保留底层技术栈**：保留 Jetpack Compose（Foundation 1.13+）、Material 3 Expressive、Navigation 3、BetterText、Coil 3、Haze 与 Koin；不换框架，不改 WebView 聊天流。
- **轻量客户端尺度**：保持 `Conversation → MessageNode → UIMessage → UIMessagePart` 消息树、PRoot 工作区与供应商模型数据 100% 兼容。除 Phase 03 将 `conversation_folder` 升级为全局 `Project`（Room `38 → 39`）外，**严禁新增任何渲染缓存表、UI 状态落盘日志或额外 Gradle 模块**。

## 2. 四条前端核心不变量（MUST）

| 不变量 | 核心契约 |
| --- | --- |
| **U1 · 单向只读派生** | 展示层仅为 `ConversationDisplay` + `ContextHistory` 的确定性投影，绝不反向拼装或持有独立 `Conversation` 副本；正常聊天与长图导出共用同一套块级投影语义，消除平行拆块分支。 |
| **U2 · 逻辑消息与列表项解耦** | 业务定位（置顶锚点、搜索/概览跳转、分支定位、多选）只认 `nodeId / messageId`；`LazyColumn` 只认带稳定复合 `key` 与明确 `contentType` 的扁平 `TimelineItem`，唯一经 `TimelineIndexMap` 双向换算，禁止裸用消息下标驱动列表滚动。 |
| **U3 · 单次组合与文档复用** | 表格单元格在同一布局周期内**只组合一次**（废除 `h1/h2`、`b1/b2` 双套 `SubcomposeLayout` 槽位）；已封口消息的 `MarkdownDocument` 提升至页面级有界 LRU 缓存（按字符权重封顶），流式尾部独立增量解析，离屏重入零重解析。 |
| **U4 · 交互态与挂载态分离** | 未提交用户交互（`ask_user` 草稿、手动展开的思考/工具步骤）收归页面级 `ChatUiInteractionState`（按 `messageId / toolCallId` 索引），禁止用无键 `remember` 绑在列表子项上；具有业务语义的曝光（如调试审批卡 `onShown`）仅在真实进入可见视口时触发，预取阶段严禁触发。 |

## 3. 六条高频 UI 反模式与「触达即清扫」纪律

不设专门的全仓审美普查期。**凡各阶段打开修改的文件及其同目录直接关联子组件，必须对照以下 6 条标尺顺手清扫；未触及的无关目录严禁漫游修改**（遗漏边角留待真机日常随手补刀）：

1. **控件混用清退**：开关统一用 MD3 `Switch`（分组内用 `CardGroup.switchItem`），清退 `me.rerere.ui.components.Switch`；确认弹窗统一用 `RikkaConfirmDialog`，不手搓裸 `AlertDialog` 拼杂乱确认框。
2. **分段组替代分割线卡片**：设置、属性与菜单分组统一走 `CardGroup`，清退老式 `Card + HorizontalDivider` 或手拼 `Surface + Row` 表单行。
3. **标准迷你触控容器**：表格栏、代码块头、卡片角的操作图标统一使用标准触控与水波纹容器（视觉图标可紧凑，触控热区与无障碍角色规整），禁止裸写 `Icon + Modifier.onClick + size(16.dp)`。
4. **去套娃边框**：禁止同一区域内“气泡套 `Card` 再套 `1.dp` 硬描边”；优先用 `surfaceContainerLow / Default / High` 底色阶差建立层级。
5. **禁浮层叠浮层**：禁止在 `Drawer` 或 `ModalBottomSheet` 之上再套一层高占屏比 `ModalBottomSheet` 做二级选择；优先采用面板内联状态切换或单层导航头。
6. **字阶与间距收敛**：标题优先采用 MD3 Expressive 强调字阶（如 `titleSmallEmphasized`），清理随手硬编码的 `5.dp / 7.dp / 13.sp` 等非标魔数。

## 4. 五步直通路线图与真机验收节点（阶段状态只在此表登记）

按顺序单线推进，**同一模块只开一次刀，不写双轨过渡代码**。全流程仅在 **2 个里程碑节点**打包 `[apk]` 做真机量化与交互合验：

| 阶段与施工单 | 核心交付内容 | 真机验收节点 | 状态 |
| --- | --- | --- | --- |
| [01 · 设计底座与单阶段表格引擎](ui-refactoring/phase-01-table-and-design-primitives.md) | 单次子组合表格布局引擎（兼顾 Markdown 与 `ChartTable`）、`RenderDiagnostics` 对齐、清退重复 `Switch` 与裸图标按钮 | 免打包（并入节点 A） | 已完成 |
| [02 · 展示投影、文档缓存与扁平时间线](ui-refactoring/phase-02-timeline-and-markdown-pipeline.md) | `TimelineProjection`、有界 `MarkdownDocument` 缓存、扁平 `ChatList` + 双侧缓存窗口、`TimelineIndexMap`、`ChatUiInteractionState`、长图导出合流 | **节点 A**（`E2E-UI-PERF-001` + `E2E-UI-TIMELINE-001`） | 已完成（维护者签收） |
| [03 · Project 空间模型与会话导航合流](ui-refactoring/phase-03-project-space-and-navigation.md) | Room `38 → 39` 全局 `Project`（可绑默认工作区/项目 Prompt/预设）、Web 目录接口同步、侧栏浏览态与活跃聊天解耦、`ChatDrawer` 与 `imMode` 导航合流 | 免打包（并入节点 B） | 已完成（真机待节点 B） |
| [04 · 聊天页编排、输入区与控制面板重组](ui-refactoring/phase-04-chat-composer-and-panels.md) | `ChatSendController` 统一发送决策、`ChatInput` 三段拆解、`FilesPicker` 重组为四分区 `ChatControlSheet`、思考与工具卡片视觉减负 | 免打包（并入节点 B，可按需提前打体验包） | 已完成（真机待节点 B） |
| [05 · 高复杂度配置页与预设页收口](ui-refactoring/phase-05-settings-modernization.md) | 助手页对齐纯 Agent Preset 定位；按 `CardGroup` 拆解四大超千行配置页（供应商 / TTS / 工作区 / 搜索）至各主文件 `<= 600` 行 | **节点 B**（`E2E-UI-PROJECT-001` + `E2E-UI-PANEL-001`） | 进行中（批次 2 待节点 B 真机验收） |

## 5. 明确不做（Out of Scope · 严禁自行启动）

- **不换底层框架**：不切 Flutter / RN / WebView 消息流，不重写 BetterText 解析内核或 Compose Navigation 3。
- **不侵入后端执行内核**：不修改 `TurnEngine`、`AgentLoop`、`LocalModelBackendAdapter`、`AcpBackend` 的执行与持久化语义。
- **不造重型前端基础设施**：不做每条消息独立 ViewModel、不做磁盘级 Markdown AST/排版持久化缓存、不引入全局 UI 事件总线或复杂 DSL 抽象层。

## 6. 施工、三道门禁与极简交接纪律

**一个会话最多推进一个 Phase（可拆分为多个可独立通过检查的提交批次）**；单主线模型亲自读、改、验，不派写代码子代理。遵循 [AGENTS.md](../AGENTS.md) 与 [FAST_CHECK.md](../tools/FAST_CHECK.md)。

1. **三道刚性验收门禁**（每份施工单以此为准，缺一不可）：
   - **静态结构与瘦身门禁**：严格满足施工单列出的文件行数上限（`wc -l`）与旧符号/反模式零残留检查（`rg`）。
   - **纯 JVM 定量单测 + 本地集成门禁**：展示投影、索引映射、发送决策、Room 迁移等纯逻辑断言实跑通过，批次收口通过无过滤 `./tools/fast-check.sh pre-push`（Phase 03 触及 Web 加 `--with-web`，触及字符串/XML 加 `resources`）。
   - **里程碑真机验收**：中间批次默认 `verify` 免装机；到达 **节点 A / 节点 B** 时末次提交标记 `[apk]`，按 [前端运行时验收手册](ui-refactoring/acceptance-ui.md) 用 `debug_render` 与 `debug_*` 完成闭环。
2. **极简交接（≤ 20 行）**：施工单末尾 `### 最新交接` 只写当前状态、关键设计取舍与下一步动作（严格 ≤ 20 行），历史细节交由 `git log`。

**新会话启动提示词（直接复制）：**

> 在 `main` 按 `docs/ui-refactoring-plan.md` 当前入口和对应施工单的「最新交接」，推进当前阶段的最小可交付批次。严格遵守前端总纲四条不变量、触达即清扫标尺、Out of Scope 禁令与三道验收门禁，不派写代码子代理。中间批次跑通 `fast-check` 直接推进，到达里程碑节点再打包做真机验收；收尾更新 20 行以内最新交接，不跨阶段。
