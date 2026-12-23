# Phase 04 · 确定性请求编译与旧 RP 彻底清退

[返回总纲](../architecture-refactoring-plan.md) · 前置：[02 执行内核](phase-02-turn-engine.md)、[03 工具与工作区](phase-03-tool-workspace-runtime.md) · 下游：[05 双速 Web SSE](phase-05-web-sse.md)、[06 ACP 接入](phase-06-acp-backend.md)

**当前节点：04A/04B 代码门禁通过，已与 Phase 03 通过节点 3 真机合验。** 本阶段在现有 `ChatRequestFactory` 与 `ContextProjection` 基础上一次性完成**“拔除 4 类旧 RP 执行改写链 + 删除全部旧 RP 配置界面 + 落地确定性全量请求编译与附件内存去重”**，彻底消除篡改代码/双花括号/思考签名的历史包袱，且零数据库迁移风险。

## 1. 范围与源码入口

先读 `docs/context-management.md`。追踪 `data/ai/ChatRequestFactory.kt`、`data/ai/context/{ContextHistory,ContextProjection,ContextPlanner,ContextManager}.kt`、`service/SessionContext.kt`、`data/ai/transformers/` 全部实现与注册点、`:ai` 的 `provider/` 与 `ui/StreamChunkHandler.kt`，以及旧 RP 界面文件（`ui/pages/extensions/PromptPage.kt`、`AssistantPromptPage.kt`、`AssistantExtensionsPage.kt`、`ExtensionSelector.kt`、`ExtensionContent.kt` 与 `web-ui/app/components/input/extension-picker.tsx`）。

**边界禁令**：不重写五大 Provider HTTP 传输或水位算法；不做 `cacheDir/derived/` 磁盘派生缓存；不做跨轮 `PromptEpoch` 增量前缀状态机。

## 2. 核心正向契约（MUST）

### 04A · 拔除旧 RP 执行链并同步摘除 RP UI（保留底层空壳字段）

1. **彻底断开 4 类改写链**：
   - 物理删除并从所有发送、编辑、重生成、排队、压缩与流式输出路径移除：`TemplateTransformer`（Pebble 模板）、`PromptInjectionTransformer`（词书/模式深度注入）、`RegexOutputTransformer` 与 `replaceUserRegexes`（输入输出正则改写）。
   - 将 `PlaceholderTransformer` 收敛为纯 `SystemPromptVariables`：**仅对助手与会话级 System Prompt 文本**展开 8 个静态变量（`{{char}}`、`{{model_name}}`、`{{cur_date}}`、`{{locale}}`、`{{timezone}}`、`{{device_info}}`、`{{system_version}}`、`{{user}}`，同轮取值稳定，未知 `{{...}}` 原样保留），**严禁扫描用户/助手历史消息、工具输入输出、附件或记忆内容**。
   - 用无全局流外状态的纯 `ThinkTagParser`（仅解析本步新增流式文本并保护原生 Reasoning 签名）与显式注入 `FilesManager` 的 `GeneratedMediaSaver`（仅终态落盘一次）接替输出处理，随后清理无消费者的旧 Transformer 框架。
2. **摘除旧 RP 界面噪音，保留底层序列化空壳**：
   - 删除 `PromptPage.kt`（1,200+ 行）、`ExtensionSelector.kt`、`ExtensionContent.kt`、`web-ui` 的 `extension-picker.tsx` 及 `RouteActivity`、`ChatList`、`AssistantExtensionsPage`、`AssistantPromptPage`、Web 路由中的词书/模式注入/消息模板/正则编辑入口。
   - **保留** `Settings`、`Assistant`、`ConversationConfig`、`ConversationEntity` 中的历史空壳字段（如 `lorebookIds`、`messageTemplate`、`regexes` 等默认值属性）与旧版 JSON 迁移器不动，确保所有旧备份、旧配置与存量 SQLite 数据库零迁移报错。

### 04B · 确定性全量请求编译与附件轻量内存去重

1. **只读投影与四段确定性组装**：
   - 在 `prepareStep` 中按真实有效前缀构建请求（重生成不读被替换回复及后续节点；压缩、记忆、标题/建议与跨会话检索统一服从 `ContextHistory` 排除规则）。将大输出折叠与附件省略内联为只读请求视图，**不向持久化 `UIMessagePart.metadata` 写临时标记**；实际发出的 `StepRequest` 必须等于预算测算通过的请求（取消不消耗 `:ONCE` 临时恢复）。
   - 单次全量编译固定按四段顺序组装：**`0 System`（已展开 8 变量的提示词 + 工具与工作区静态说明） → `1 置顶视觉书`（按需合成非持久 USER 消息） → `2 有效交接与可见历史`（代码、`{{...}}` 与签名原样保持） → `3 动态尾部`（当前 cwd、`AGENTS.md` 变更、宿主授权态、当步 `Notice`，置于合法尾部且不拆散工具调用/结果对或签名链）**。
   - 模型能力差异（PDF 模式、视觉书规格、内置搜索、签名策略等）统一由 `:ai` 的 `ProviderCapabilities` 解析，不在 `:app` 新增 `ProviderSetting` 子类分支。
2. **附件轻量内存去重**：数据库保留原始 `Image` / `Document` Part；已被上下文标为 `omitted` 的附件直接跳过解析与编码；活跃附件仅复用 `ImageEncodeCache`、视觉书内存缓存或同轮有界内存去重（键含 URI、大小/修改时间与能力模式，失败/取消不缓存半成品）。

## 3. 刚性验收门禁

- **结构与瘦身硬指标**：
  - [x] `PromptPage.kt`、`TemplateTransformer.kt`、`PromptInjectionTransformer.kt`、`RegexOutputTransformer.kt`、`extension-picker.tsx` 已物理删除，`rg "TemplateTransformer|PromptInjectionTransformer|RegexOutputTransformer|PromptPage|ExtensionSelector" app/src/main/ web-ui/` 命中数为 `0`。
  - [x] 含旧 RP 字段的存量 `Settings` / `ConversationEntity` JSON 样本反序列化完全兼容。
- **定量单测断言与本地集成门禁**：
  - [x] **历史零篡改与 8 变量断言**：用户与助手消息中包含 `{{user}}`、`{% if %}`、代码块及旧正则匹配词时，经发送、编辑、流式输出与续跑后原文及思考签名 `100%` 字节级原样保留；System Prompt 中的 8 个变量准确展开且未知 `{{foo}}` 原样保留。
  - [x] **黄金请求快照断言**：五种请求格式全部通过 Phase 00 `ProviderRequestGoldenTest` 对照（任何快照更新仅限移除旧 RP 带来的预期净差异，逐项可解释）。
  - [x] **省略跳过与同轮去重断言**：已 `omitted` 附件的文档解析/图片编码调用计数 `== 0`；同轮内「预算测量 + 实际发送」对同一未省略附件的解析计数 `== 1`。
  - [x] `./tools/fast-check.sh ai` 与 `./tools/fast-check.sh pre-push --with-web`（触及 `:document` 则加 `:document:test`）全绿。
- **节点 3 真机调试验收（合并验收 Phase 03 + Phase 04）**：
  - [x] 打包 `[apk]` 安装后，通过自动调试会话跑通 [E2E-TOOL-001](acceptance.md#e2e-tool-001)（真实工具审批允许/拒绝）与 [E2E-CTX-003](acceptance.md#e2e-ctx-003)（包含 `{{user}}` 代码块消息并调 `debug_read(view=request)` 验证真机最终请求投影零篡改、正文保护生效）。

### 最新交接

- **节点 3 PASS**：用户确认已安装最新 CI；`main` Release `2e3c09b6`（含 Android 工作区路径修复），[Run 51231826328](https://github.com/sakihado/rikkahub/actions/runs/51231826328) 测试与 ARM64 打包成功。
- **代码门禁**：旧 RP 静态检查零残留；复核既有 `ai`、`resources`、`pre-push --with-web`、`:workspace:test` 与修复后 `pre-push` 均通过。JUnit 343 + 431 + 69 项，含五类黄金样本，零失败、错误或跳过。
- **E2E-CTX-003 PASS**：设置含已知变量的 System 后，同一步 `request` 中受保护正文为 `ORIGINAL:PINNED`，含 `{{user}}` 和未知占位符的代码块对应 USER `sourceTextExact=true`，`systemExpansionMatches=true`。
- **E2E-TOOL-001 PASS**：首次未开启命令审批的调用不计入。独立测试区开启审批后，两次 `RIKKAHUB_LOCAL` 的 `workspace_shell` 均先持久化待审，`pending=true`、输出空、`toolCalls=0`。
- **本机允许**：`tool_approval=approved` 后仅一次 `tool_started` / `tool_returned`，`exitCode=0`，标准输出与固定标记一致。
- **本机拒绝**：`tool_approval=denied` → `tool_denied`，`toolCalls=0`，无 `tool_started`。仅回填拒绝错误；`executed=true` 表示已有输出，不代表命令启动。
- **清理与停止点**：已解除正文保护；两个目标均空闲、无待审，队列为空且未暂停。节点 3 收口，Phase 05 留待新会话。
