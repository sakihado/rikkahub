# Phase 05 · 高复杂度配置页与预设页收口

[返回总纲](../ui-refactoring-plan.md) · 前置：[04 聊天页编排与输入面板](phase-04-chat-composer-and-panels.md)

**当前状态：进行中（批次 1 已通过本地门禁）。** 本阶段完成前端重构的最后一块拼图：将助手配置页彻底对齐纯 Agent Preset 定位，并用统一的 MD3 Expressive `CardGroup` 与表单原语拆解仓库内四个超过千行的巨型配置页，最后在 **节点 B** 完成全量真机收官验收。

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
  - [ ] `SettingProviderDetailPage.kt`、`TTSProviderConfigure.kt`、`WorkspaceDetailPage.kt`、`SettingSearchDetailPage.kt` 四个主入口文件的物理行数**全部 `<= 600` 行**，拆出的子组件职责单一，无套壳大文件转移。
  - [ ] 上述目录及 `ui/pages/assistant/` 内零旧式 `Card + HorizontalDivider` 设置列表残留、零手搓非标开关残留。
- **定量单测与本地集成门禁**：
  - [ ] `ProviderConfigureConvertToTest`、`GlobalDiagnosticsTest` 及全部配置序列化单测保持通过。
  - [ ] 无过滤 `./tools/fast-check.sh pre-push`（若触及 `:workspace` 或 `:speech` 代码则按 `AGENTS.md` 追加 `:workspace:test` / `:speech:test`，触及字符串加 `resources`）全绿。
- **节点 B 真机收官验收**（按 [验收手册](acceptance-ui.md) 执行）：
  - [ ] 末次提交标记 `[apk]` 打包安装，完成 [E2E-UI-PROJECT-001](acceptance-ui.md#e2e-ui-project-001) 与 [E2E-UI-PANEL-001](acceptance-ui.md#e2e-ui-panel-001) 全项真机验证，回填最终验收摘要并关闭总纲全部阶段。

### 最新交接

- 状态：批次 1 已在 `main` 完成，通过 `resources`、配置/序列化定向测试与无过滤 `pre-push`（`verify`，未打 `[apk]`）。
- 已交付：
  - 助手预设：`ui/pages/assistant/` 文案对齐 Agent Preset（新增 `assistant_page_default_workspace`，明确为“Project 未指定工作区时的回退项”），`Card`→`Surface`，裸 `AlertDialog`→`RikkaConfirmDialog`/下拉菜单，数值标签改 `CardGroupValue`。
  - `SettingSearchDetailPage.kt` 1,097→139 行；拆出 `components/SearchServiceOptionsEditor.kt`（284）与 `SearchTestSection.kt`（140），全部走 `CardGroup` / `formItem` / `switchItem`，测试结果不再套 `Card`；删除加确认弹窗。
  - `WorkspaceDetailPage.kt` 1,230→328 行；拆出 `WorkspaceEnvironmentSection.kt`（382）与 `WorkspaceFilesTab.kt`（575），裸 `AlertDialog` 全部改 `RikkaConfirmDialog`；未触及 `:workspace`。
  - 未改任何 DataStore 字段名/默认值与后端语义。
- 取舍：`WorkspaceStorageMountCard.kt` 的三按钮编辑弹窗保持 `AlertDialog`（`RikkaConfirmDialog` 仅两键），留待批次 2 评估。
- 下一步（批次 2）：
  1. `SettingProviderDetailPage.kt`（1,714）与 `TTSProviderConfigure.kt`（1,379）各拆至 `<= 600` 行，按职责分文件并清扫 6 条反模式。
  2. 跑 `resources` 与无过滤 `pre-push`（触及 `:speech` 则追加 `:speech:test`）。
  3. 末次提交标 `[apk]`，执行节点 B：`E2E-UI-PROJECT-001` + `E2E-UI-PANEL-001`，回填摘要后关闭总纲。
- 环境提示：WSL 非交互 shell 需先导出 `JAVA_HOME`（`~/.local/share/jdk-21`）与 node-22/pnpm 的 `PATH` 再跑 `fast-check.sh`。
