# Phase 05 · 高复杂度配置页与预设页收口

[返回总纲](../ui-refactoring-plan.md) · 前置：[04 聊天页编排与输入面板](phase-04-chat-composer-and-panels.md)

**当前状态：进行中（批次 2 待节点 B 真机验收）。** 本阶段完成前端重构的最后一块拼图：将助手配置页彻底对齐纯 Agent Preset 定位，并用统一的 MD3 Expressive `CardGroup` 与表单原语拆解仓库内四个超过千行的巨型配置页，最后在 **节点 B** 完成全量真机收官验收。

## 1. 范围与源码入口

- 助手预设管理：`app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/`（`AssistantPage.kt` 及 `detail/*`）。
- 四大超千行配置页：
  1. `app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingProviderDetailPage.kt`（1,714 行）
  2. `app/src/main/java/me/rerere/rikkahub/ui/pages/setting/components/TTSProviderConfigure.kt`（1,379 行）
  3. `app/src/main/java/me/rerere/rikkahub/ui/pages/extensions/workspace/WorkspaceDetailPage.kt`（1,230 行）
  4. `app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchDetailPage.kt`（1,097 行）

## 2. 核心设计契约（MUST）

1. **助手页回归纯 Agent Preset 心智**：
   - 检查并理顺 `AssistantPage` 与 `detail/*` 各子页（基础提示词、请求参数、本地工具、MCP、扩展与记忆）：文案与交互围绕“新建对话的角色模板与工具预设”组织，清理残留的“助手私有文件夹/跨助手会话归属”陈旧引用；默认工作区等属性清晰表达为“未指定 `Project` 工作区时的预设回退项”。
2. **四大超长配置页按职责物理拆解与 MD3E 对齐**：
   - **`SettingProviderDetailPage.kt`**：分离供应商鉴权与连通性测试面板、模型列表与分组检索、单模型参数编辑表单（`ModelSettingsForm` / 自定义请求头 / 能力开关），避免 1,700 行状态与弹窗混居一处。
   - **`TTSProviderConfigure.kt`**：按引擎配置表单与公共试听/音色选择部件拆分子文件，统一输入框与分段单选行样式。
   - **`WorkspaceDetailPage.kt`**：分离本地 PRoot / SSH 连接配置、环境状态与生命周期操作、关联工具/挂载目录设置，绝不破坏 `:workspace` 底层运行契约。
   - **`SettingSearchDetailPage.kt`**：将各搜索源（Tavily / Exa / Zhipu / Doubao / SearXNG / 自定义 JS 等）的参数编辑器与连通性测试卡片模块化，把散落的 `Card + Column + Switch` 全部对齐至 `CardGroup` / `formItem` / `switchItem`。
3. **行为与序列化 100% 保真**：
   - 本阶段纯属 UI 物理拆解与视觉规范统一：**严禁改动任何 `ProviderSetting`、`SearchCommonOptions`、`TTS` 或 `Workspace` 的 DataStore JSON 字段名与默认值**，确保已有配置零迁移损耗。触达文件全面执行总纲 6 条 UI 反模式清扫。

## 3. 刚性验收门禁

- **结构与物理瘦身门禁**：
  - [x] `SettingProviderDetailPage.kt`、`TTSProviderConfigure.kt`、`WorkspaceDetailPage.kt`、`SettingSearchDetailPage.kt` 四个主入口文件的物理行数**全部 `<= 600` 行**，拆出的子组件职责单一，无套壳大文件转移。
  - [x] 上述目录及 `ui/pages/assistant/` 内零旧式 `Card + HorizontalDivider` 设置列表残留、零手搓非标开关残留。
- **定量单测与本地集成门禁**：
  - [x] `ProviderConfigureConvertToTest`、`GlobalDiagnosticsTest` 及全部配置序列化单测保持通过。
  - [x] 无过滤 `./tools/fast-check.sh pre-push`（若触及 `:workspace` 或 `:speech` 代码则按 `AGENTS.md` 追加 `:workspace:test` / `:speech:test`，触及字符串加 `resources`）全绿。
- **节点 B 真机收官验收**（按 [验收手册](acceptance-ui.md) 执行）：
  - [ ] 末次提交标记 `[apk]` 打包安装，完成 [E2E-UI-PROJECT-001](acceptance-ui.md#e2e-ui-project-001) 与 [E2E-UI-PANEL-001](acceptance-ui.md#e2e-ui-panel-001) 全项真机验证，回填最终验收摘要并关闭总纲全部阶段。

### 最新交接

- 批次 2：供应商详情 1,714 → 207 行（配置与测试、可排序列表、远端检索、模型表单）；新增/编辑共用单层面板，覆盖草稿独立确认，账号不复制凭据。
- TTS 1,379 → 121 行：13 种引擎分表单，共用密钥、地址、模型、音色和试听控件。工作区挂载编辑改用 `RikkaConfirmDialog`，保留删除、校验与可写切换。工作区/搜索入口 328/139 行。
- 用户追加行为变更：列表及详情均可确认删除内置提供商。未存储列表仍用初始模板，已存列表（包括空列表）不再补齐；推荐页可手动添加缺失模板，不恢复已删的个人配置。未改 JSON 字段、默认值或 `:workspace` / `:speech` 代码。
- 本地 PASS：结构扫描、`resources`、定向 App 81 项（含存储重开、13 引擎 JSON 往返、提供商转换、全局诊断与挂载路径）、`:speech:test` 51 项；无过滤 `pre-push`（AI 354、App 575），各组均无失败或跳过。
- 节点 B：未核对安装构建，未操作真机会话、未发起生成或审批。先备份，覆盖安装后核对 `[apk]` 源码 SHA / CI Run ID，按 [手册](acceptance-ui.md) 验收。
- `E2E-UI-PROJECT-001` BLOCKED：待 38 → 39 实机升级证据、历史数据、侧栏切换、双预设同 Project 继承 PRoot 快照及 Web 目录联验。
- `E2E-UI-PANEL-001` BLOCKED：待点验运行条、普通/长按发送、控制面板及五类配置保存返回；另用临时模板点验删除、重启和手动加回。两卡签收后关闭总纲。
