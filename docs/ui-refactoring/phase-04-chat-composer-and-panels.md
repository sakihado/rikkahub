# Phase 04 · 聊天页编排、输入区与控制面板重组

[返回总纲](../ui-refactoring-plan.md) · 前置：[03 Project 空间与导航合流](phase-03-project-space-and-navigation.md) · 下游：[05 配置页与预设页收口](phase-05-settings-modernization.md)

**当前状态：已完成（本地门禁全绿，真机验收并入节点 B）。** 在 `Project × Assistant` 模型与扁平时间线均已定型的基础上，本阶段拆解职责严重膨胀的 `ChatPage.kt`（940 行）、`ChatInput.kt`（930 行）与名不副实的 `FilesPicker.kt`（849 行），收敛 Agent 思考与工具卡片的信息密度，并一并修复扁平时间线分段气泡的视觉连续性回归。

## 1. 范围与源码入口

- 聊天编排：`app/src/main/java/me/rerere/rikkahub/ui/pages/chat/{ChatPage,ChatVM}.kt`、`ui/hooks/ChatInputState.kt`。
- 输入与控制中心：`app/src/main/java/me/rerere/rikkahub/ui/components/ai/{ChatInput,ChatInputHaze,FilesPicker,AttachmentChips,MessageQueuePanel,BackgroundTasksSheet,AcpControls,SearchPicker,McpPicker,WorkspaceSelectSheet,WorkspaceCwdPicker}.kt`。
- 执行过程展示：`app/src/main/java/me/rerere/rikkahub/ui/components/ui/ChainOfThought.kt`、`ui/components/message/{ChatMessageTools,tools/ToolUI}.kt`。

## 2. 核心设计契约（MUST）

1. **统一发送决策控制器（`ChatSendController`）**：
   - 将散落在 `ChatPage.kt` 闭包中的“普通发送”、“长按仅追加消息（`answer = false`）”与“编辑历史消息”抽成纯 Kotlin 决策器。
   - 显式区分各模式的校验规则（例如普通发送校验模型或活跃 ACP 会话、ACP 模式拦截非纯文本附件与 `needsReset` 提示、仅追加模式允许无模型落库但同样校验非空内容），返回结构化动作或错误提示码，彻底消除 `ChatPage` 内双套相似却不对称的条件分支。
2. **`ChatInput` 三段式物理拆解**：
   - 拒绝把语音权限、音效预加载、自动补全弹窗、模型弹窗、全屏编辑器、后台任务和队列横幅全部堆在单一 930 行组件中，拆分为三个职责单一的组合层：
     1. **顶部运行状态条（`ChatStatusStrip`）**：统一承载排队消息、运行中后台 Shell 任务、工作区宿主权限提醒、ACP 远端会话状态胶囊。
     2. **核心输入编辑器（`ChatComposerField`）**：文本编辑、附件预览条、`@ / /` 自动补全、全屏展开编辑与编辑态推理文本入口。
     3. **底部动作栏（`ChatComposerBar`）**：`+` 控制中心入口、模型/预设胶囊、ASR 语音输入（独立封装权限与音效副作用 hook）及发送/停止按钮。
3. **`FilesPicker` 清退并重组为四分区 `ChatControlSheet`**：
   - 物理清退 `FilesPicker.kt` 旧命名与杂糅状态，新建 `ChatControlSheet`（单层清晰导航，禁止 Sheet 上再叠高占屏比二级 Sheet）：
     - **添加内容**：相机、相册、视频、音频、文件、涂鸦、语音对话入口。
     - **模型与工具**：联网搜索开关与源、MCP 服务、技能与本地扩展。
     - **工作环境**：当前绑定工作区（继承自 `Project` 或会话覆盖）、工作目录（CWD）、宿主访问开关、ACP 外部 Agent 会话控制。
     - **上下文维护**：Token 占用概览、上下文压缩、附件瘦身、历史裁剪。
4. **Agent 执行过程视觉减负与触达清扫**：
   - 收敛 `ChainOfThought` 与 `ChatMessageTools` 的容器层级：优先以紧凑的进度行 + 底色阶差呈现执行轨迹，仅对待用户审批/回答（`isPending`）的步骤自动突出展开，消除多层嵌套硬描边卡片。本阶段触达文件全部按总纲 6 条 UI 反模式清扫完毕。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [x] `ChatPage.kt` 物理行数 `<= 500` 行；`ChatInput.kt` 主文件 `<= 450` 行；新 `ChatControlSheet.kt` 主文件 `<= 450` 行。
  - [x] 旧 `FilesPicker.kt` 已物理删除或清退（`rg '\bFilesPicker\b' app/src/main` 匹配数为 `0`）。
- **定量单测与本地集成门禁**：
  - [x] **`ChatSendControllerTest`**：纯 JVM 覆盖普通发送、长按仅追加（`answer = false`）、历史编辑、空输入拦截、无模型拦截、ACP 含图片/文件拦截、ACP `needsReset` 空闲拦截与生成中取消分支。
  - [x] `ChatInputStateTest`、`VoiceSessionControllerTest` 等既有单测及无过滤 `./tools/fast-check.sh pre-push`（触及字符串加 `resources`）全绿。
- **里程碑真机验收**：默认并入 **节点 B** 合验（若维护者需提前体验新侧栏 + 新输入区，可在本阶段末次提交标 `[apk]` 提前跑一次体验包）。

### 最新交接

- 状态：Phase 04 代码与门禁已完成，真机验收并入节点 B；下一阶段推进 [Phase 05 · 高复杂度配置页与预设页收口](phase-05-settings-modernization.md)。
- 编排与输入拆解：抽出纯 Kotlin `ChatSendController`（统一发送、长按仅追加、历史编辑、生成中取消与 ACP 校验）及 `ChatTopBar.kt`，`ChatPage.kt` 降至 493 行；`ChatInput.kt`（198 行）拆分为 `ChatStatusStrip`、`ChatComposerField`、`ChatComposerBar`（含独立 `rememberAsrDictationHandle`）。
- 控制中心与触达清扫：物理删除 `FilesPicker.kt`（`rg '\bFilesPicker\b' app/src/main` 为 0），重组为四分区单层导航 `ChatControlSheet.kt`（335 行，子分区/工作区/CWD 全部面板内联切换，消除二级 Sheet 套娃）；触达弹窗统一收口 `RikkaConfirmDialog`。
- 过程卡片减负与时间线气泡/空白段修复：`ChainOfThought` 与 `ChatMessageTools` 改用无描边底色阶差与紧凑进度行，仅 `isPending` 步骤自动高亮展开；新增 `BubbleSegment`（`SINGLE/FIRST/MIDDLE/LAST`）恢复多切片视觉连续气泡（同步覆盖 `ChatList` 与 `ConversationExport`）；`groupMessageParts` 忽略纯空白 `Text Part`（保原始 `partIndex` 与原文）且 `addMarkdown` 跳过零块文档，消除连续工具链被打断与空白小气泡。
- 门禁：通过 `resources`、`:app:compileGithubDebugAndroidTestKotlin`、`ChatSendControllerTest`（11 例）、`ChatMessageCotTest`、`TimelineProjectionTest` 气泡与空白段回归测试及无过滤 `./tools/fast-check.sh pre-push`。
