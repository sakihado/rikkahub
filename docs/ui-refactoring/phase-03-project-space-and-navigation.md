# Phase 03 · Project 空间模型与会话导航合流

[返回总纲](../ui-refactoring-plan.md) · 前置：[02 展示投影与扁平时间线](phase-02-timeline-and-markdown-pipeline.md) · 下游：[04 聊天页编排与输入面板](phase-04-chat-composer-and-panels.md)

本阶段把 `Assistant` 从“硬隔离账号容器 + 记忆/工作区作用域 + 角色模板”的三重冲突身份中彻底解放出来：**将旧助手私有文件夹升级为全局跨助手的 `Project`（空间），让 `Assistant` 回归纯粹的 Agent 角色与工具预设，并合并分裂的 `ChatDrawer` 与 `imMode` 首页导航**。

## 1. 范围与源码入口

- 数据模型与 Room 迁移：`app/src/main/java/me/rerere/rikkahub/data/db/{AppDatabase.kt,entity/ProjectEntity.kt,dao/ProjectDAO.kt,migrations/Migration_38_39.kt}`、`app/schemas/me.rerere.rikkahub.data.db.AppDatabase/`、`data/model/{Project,ConversationDirectory,Conversation,ConversationConfig,Assistant}.kt`、`data/repository/{ProjectRepository,ConversationRepository}.kt`、`service/{ConversationMetadataController,ConversationFacade}.kt`。
- 原生导航与侧栏/首页：`RouteActivity.kt`、`ui/pages/chat/{ChatDrawer,ChatDrawerVM,ConversationList,ProjectControls}.kt`、`ui/pages/home/*`、`ui/pages/history/{HistoryVM,HistoryPage}.kt`。
- Web 同步适配：`web/routes/{FolderRoutes,EventsRoutes,ConversationRoutes}.kt`、`web/dto/WebDto.kt`、`web-ui/app/hooks/use-folders.ts`。

## 2. 核心设计契约（MUST）

1. **Room `38 → 39` 全局 `Project` 升级与零损数据底线**：
   - 保留 `1.json`..`38.json` 全部历史 Schema 不动，新增 `39.json` 与 `38 → 39` 迁移及真实 SQLite 迁移测试。
   - **三条数据兼容硬底线**：
     1. **工作区 100% 完好**：`filesDir/workspaces/` 与现有会话 `ConversationConfig.workspaceId`、`workspace_cwd` 零改动保留。
     2. **会话、消息树、供应商与模型 100% 完好**：不碰消息节点表与 `SettingsStore` 供应商/模型列表。
     3. **历史会话与原助手绑定 100% 保留**：保留 `ConversationEntity.assistant_id`；升级 `conversation_folder` 表为全局跨助手 `Project`（移除按 `assistant_id` 硬隔离过滤，扩充可选 `workspace_id`、`default_assistant_id`、`system_prompt` 列），迁移时清空旧私有目录残留并置 `UPDATE ConversationEntity SET folder_id = ''`，所有老会话带着原助手绑定完整留在默认全部/未归档视图。
2. **`Project`（环境空间）× `Assistant`（Agent 预设）正交契约**：
   - 全局 `settings.assistantId` 退化为纯新建默认记忆项（`lastUsedAssistantId` 语义），禁止任何列表查询或页面生命周期监听它做整页强制重载。
   - 在某个 `Project` 下新建会话时，按 **`Project` 默认环境（`workspaceId`、项目级补充 Prompt、默认预设）+ 用户当前所选 `Assistant` 预设 → 生成 `ConversationConfig` 快照**；会话归属变更继续经 `ConversationMetadataController` 同步活跃 `ConversationSession` 内存态后再落库。
   - 废除“跨助手搬家（`moveConversationToAssistant`）”心智与冗余入口；同一个 `Project` 内可自由混放不同 `Assistant` 预设的会话（列表项直接展示对应预设小头像）。
   - Ktor `FolderRoutes`、`EventsRoutes` 与 `web-ui` 的 `useFolders` 同步改为全局 Project/目录列表，不再随助手切换重置目录。
3. **浏览态与激活态解耦 & 导航合流**：
   - **切换筛选绝不刷掉右侧活跃聊天**：侧栏（及宽屏/首页列表）维护独立的浏览筛选态（`全部 / 未归档 / 指定 Project` + 可选 `Assistant` 快捷筛选胶囊）；点击筛选只更新列表流，绝不调用 `navigateToChatPage` 销毁当前正在阅读或流式生成的 `ChatPage`。仅当点击具体历史会话或明确点“新建对话”时才切换右侧会话。
   - **拔除浮层套娃与双轨导航**：清退抽屉底部占屏 80% 的 `AssistantPicker` 弹窗与重复的三个助手管理入口，按上下父子层级直观排布空间与预设筛选；消除经典侧栏与 `imMode`（`HomePage`）在会话分页/筛选上的平行重复状态机，统一复用同一套会话目录组件与 VM 逻辑。触达文件同步执行总纲 6 条 UI 反模式清扫。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [x] `app/schemas/me.rerere.rikkahub.data.db.AppDatabase/39.json` 已提交且 `1.json`..`38.json` 零篡改。
  - [x] 重构后的侧栏主文件 `ChatDrawer.kt` 物理行数 `<= 450` 行（原 1,047 行）；旧 `moveConversationToAssistant` UI 弹窗与抽屉底栏 `AssistantPicker` 套娃弹窗清退（`rg 'moveConversationToAssistant' app/src/main` 为 `0`）。
- **定量单测与本地集成门禁**：
  - [x] **SQLite `38 → 39` 迁移单测**：在 v38 库内预置多助手会话、带 `workspaceId` 的 `ConversationConfig` 与旧私有文件夹，迁移至 v39 后断言：所有会话正文、`assistantId`、`workspaceId` 100% 原样可读，`folderId` 安全归空，新建全局 `Project` 可混放不同 `assistantId` 的会话。
  - [x] **空间新建快照与筛选隔离单测**：断言在绑定了 `workspaceId` 与 `defaultAssistantId` 的 `Project` 内新建会话时，`ConversationConfig` 准确继承空间工作区；断言更新侧栏筛选状态不触发当前活跃会话变更或全局设置写盘风暴。
  - [x] 无过滤 `./tools/fast-check.sh pre-push --with-web`（若改字符串加 `./tools/fast-check.sh resources`）全绿。
- **里程碑真机验收**：本阶段免独立打包，并入 **节点 B** 跑 [E2E-UI-PROJECT-001](acceptance-ui.md#e2e-ui-project-001) 验证覆盖安装数据保留、PRoot 连通与侧栏秒切。

### 最新交接

- Phase 03 本地门禁通过，按 `verify` 交付；未打包、未做真机验收，未启动 Phase 04。
- Room 38 → 39 只重建 `conversation_folder` 并清空旧 `folder_id`；旧私有目录不保留，历史会话原预设、消息树、工作区与 cwd 不变。保留 `/folders` 和 `folderId` 线格式。
- 新建预设优先级：显式选择 → 空间默认 → 最近使用；空间工作区优先，补充提示词独立快照并追加。移动或移出只改归属，不重绑环境。
- 经典抽屉与 IM 首页共用 `ConversationDirectory` / `ChatDrawerVM`；Web 同步双轴筛选。筛选不改活跃聊天，打开历史与 SSE 重连不写默认预设。
- `ChatDrawer.kt` 179 行，旧搬家符号 0；历史 schema 38/38 原样。真实 SQLite、快照、100 轮筛选和 Ktor HTTP/SSE 已纳入默认检查组。
- `resources`、无过滤 `pre-push --with-web` 通过（App 509、AI 343、Web 5，零失败、零跳过）。
- 下一会话按总纲入口继续；节点 B 仍须执行 `E2E-UI-PROJECT-001`，验证覆盖升级、PRoot 连通和流式聊天中切换筛选。
