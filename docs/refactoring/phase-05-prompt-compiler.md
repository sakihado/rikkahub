# Phase 05 · 上下文投影与确定性请求编译

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md) · 对照：[00 请求样本](phase-00-baseline.md)、[04 会话投影](phase-04-acp-backend.md)

**当前批次：05A · 等待前置验收。** 本阶段必做项收缩为：**① 移除 4 类旧 RP 改写执行链；② 保留仅 System 段的 8 个静态变量；③ 确定性全量请求编译通过黄金快照**。05B 仅允许轻量内存去重（不做磁盘派生缓存）；05C 跨轮 `PromptEpoch` 增量拼接降级为默认不做。

## 1. 范围与源码入口

目标：在现有 `ChatRequestFactory` 与 `ContextProjection` 基础上做去污染与确定性全量请求编译，使历史代码、双花括号与思考签名不被改写，并通过黄金快照验证。**不改写**五条 Provider 请求传输、现有水位算法或 Room 消息；不造磁盘派生缓存；不默认启动跨轮增量前缀拼接状态机；不删除旧设置 UI（留待 08 决策）。

先读 `docs/context-management.md`。App 以 `app/src/main/java/me/rerere/rikkahub/` 为根：

- `data/ai/ChatRequestFactory.kt` 的 `createContext`、`createAgent`、`buildStep`、`buildCompressionStep`、`prepareCompressionStep`、`generateCompression`；`data/ai/context/{ContextHistory,ContextProjection,ContextPlanner,ContextManager}.kt` 与 `service/SessionContext.kt`。`ContextProjection` 和 `StepRequest.measure` 已存在，优先演化它们。
- `data/ai/transformers/` 的全部注册与实际调用，`service/ChatService.kt` 的送入和编辑路径，`data/datastore/DefaultSettings.kt`、记忆与工作区提示、`data/ai/tools/ChatToolFactory.kt`。核对排队、调试、审批恢复、续写、重新生成和后台请求，不能只改默认输入列表。
- AI 的 `provider/ProviderSetting.kt`、`provider/providers/`、`ui/{Message,UIMessagePart,StreamChunkHandler}.kt`、真实文件编码和视觉书缓存。复用 `CompressionSummaryTest`、`ContextManagerTest`、`ContextV2Test`、`TransformNewPartsTest`、`ThinkTagTransformerTest`、`VisualTextPdfBookTest` 与签名/请求回放。

## 2. 05A · 先让每个请求都能解释

### 共享投影与预算（MUST）

- 请求前经 `AgentHooks.prepareStep` 选择真实有效前缀，重新生成不能读取被替换回复或后续节点。`ContextHistory` 负责当前分支、排除、交接链、保护水位、临时恢复和状态；历史回读、记忆、标题/建议、跨会话模型检索同样服从排除。用户仍能查看、搜索保留原文。排除不是给模型发一段占位符。
- 将 `HistoryTrimTransformer` 与 `AttachmentOmitTransformer` 的折叠和省略行为内联为请求视图，先省略后解析，不把临时标记写进持久 `UIMessagePart.metadata`。保留已有真实 metadata。交接只在请求边界渲染，不写回 Agent 历史。`Notice` 的一次性领取、提交、请求展开和历史位置分清，不重复消费或改写已冻结历史。
- 用完成转换的 `StepRequest` 及实际工具定义测量输入令牌与传输体积；候选裁剪/压缩后重测。保持会话策略、软目标与硬上限的区别。实际请求必须等于验算通过的请求；提交前校验来源，取消不消耗一次性恢复。维护不得挂回生成结束或再起第二个 Agent。
- 普通与压缩请求共享可见性、裁剪及适用的附件处理，压缩只使用选定材料、前一次交接和专用指令，无普通工具、不递归维护、不擅自二次截断。`AcpSessionProjector` 只共享允许投影的内容，按自身 session 语义增量交付，不向已经持有历史的外部进程重放整段本地 HTTP 消息。

### 能力归位与去污染（MUST）

`ProviderCapabilities` 由 `:ai` 根据现有 Provider、模型与模式解析，覆盖 `nativePdfMode`、`visualBookSpec`、`builtInSearchMode`、`promptCacheStrategy`、`compressionRequiresStream`、`omitDefaultMaxTokensOnCompression`、`thoughtSignaturePolicy`。逐条用 00 的请求样本约束，区分反代、Vertex 和账户适配；不在 App 再建 Provider 类型开关表。

| 从执行路径移除 | 必须保留或替代 |
| --- | --- |
| `TemplateTransformer` | 用户文本、历史代码、JSON、双花括号原样送达；不把历史当模板解析 |
| `PlaceholderTransformer` | 只对选中的助手/会话 System Prompt 文本展开变量，不扫描用户历史、工具输出、附件、记忆或拼接后的全部 System 内容 |
| `PromptInjectionTransformer` | 不再动态插入历史深度，不影响真实 handoff、上下文边界与系统工具说明 |
| `RegexOutputTransformer` 和 `replaceUserRegexes` | 响应、流式/最终展示、发送与编辑均不得借旧配置改写原文；既有已存内容不逆向猜修 |

保留默认八个变量：`{{char}}`、`{{model_name}}`、`{{cur_date}}`、`{{locale}}`、`{{timezone}}`、`{{device_info}}`、`{{system_version}}`、`{{user}}`。`SystemPromptVariables` 在稳定周期内取值冻结，未知变量原样保留。旧开关不再影响执行后应提示其状态，避免继续显示为有效；08 再删除界面与字段。

**SHOULD**：用纯 `ThinkTagParser` 和显式注入 `FilesManager` 的 `GeneratedMediaSaver` 接替旧输出链。跨 chunk 分隔符和未闭合标签按流隔离处理，无全局解析状态；只处理本步新增部分，保留真实 Reasoning 签名。预览不重复存图，最终写入一次，失败可恢复。全量调用点切换后再移除无消费者的转换框架。

## 3. 05B · 附件轻量内存去重（不做磁盘派生缓存）

- **原件不变与省略跳过（MUST）**：数据库始终保留原始 `Document` / `Image` Part；已被上下文省略（omitted）的附件不触发文档解析或编码。
- **仅限轻量内存去重（SHOULD）**：优先复用现有内存缓存（如 `ImageEncodeCache`、视觉书内存缓存），或仅在内存层做有界 LRU / 同轮去重（键包含 URI、文件大小/修改时间与模型能力模式；失败或取消不缓存半成品），避免同轮预算测算与多步工具循环重复解析同一大附件。
- **复杂度熔断（MUST NOT）**：**明确不做 `cacheDir/derived/` 磁盘派生缓存、持久化淘汰日志或跨进程派生文件管理**；进程重启后按需重新内存派生即可。

## 4. 05C · 全量编译分段顺序与跨轮增量降级

确定性全量请求编译在单次构造时遵循**投影 → 附件内存去重 → 稳定段在前 → 动态尾部在后**的排列约定（下表为单次请求内的组装顺序，不是新增存储层）：

| 区域 | 内容 | 全量编译规则 |
| --- | --- | --- |
| 0 System | 已展开 8 个静态变量的提示词、工具静态说明、工作区基础静态说明 | 不混入每步易变的 cwd 或临时状态 |
| 1 置顶视觉书 | 必要时在 System 后生成合成 USER 消息 | 位置与内容确定，不持久化该合成消息 |
| 2 有效历史 | 有效交接与当前可见历史消息 | 原文、代码、`{{...}}` 与签名原样保持 |
| 3 动态尾部 | 当前 cwd、AGENTS.md 变更、宿主授权态、当步 Notice 等动态提醒 | 放在合法尾部位置，不拆散工具调用与结果、不破坏签名链 |

**确定性全量编译（MUST）**：相同输入经全量请求编译生成确定性的输出结构，并通过 00 的请求黄金快照对照验证；撤权或排除消息立即在下一次全量编译中生效。

**跨轮 `PromptEpoch` 增量拼接默认不做（MAY · 默认冻结）**：跨轮内存 `PromptEpoch`、`FrozenPrefixBuilder` 增量索引拼接及缓存断点状态机**降级为默认不做**。在没有显著实测证明本地全量构造本身构成性能瓶颈并取得维护者批准前，禁止引入跨轮前缀缓存状态机。

## 5. 验收、回退与交接

### 阶段收口真机抽检 · [抽检手册](acceptance.md)

- **中间子批次免真机门禁**：全部以本地 `fast-check` 与离线请求黄金快照对照推进。
- **Phase 05 收口抽检**：阶段收口时抽跑 1 张核心卡 [E2E-CTX-003](acceptance.md#e2e-ctx-003)（确认请求投影、正文保护与普通对话发送在真机正常）即可；4 类旧 RP 移除、8 个 System 变量与附件内存去重均由 L2 黄金快照与单测计数器验证。

### 独立检查与收口

- [ ] 4 类旧 RP 改写执行链已移除；8 个静态变量仅在指定 System Prompt 文本展开，历史中的 `{{ ... }}`、正则、代码、工具结果与思考签名在发送/编辑/续跑中零改写。
- [ ] 确定性全量请求编译通过离线黄金快照对照（预期因移除旧 RP 产生的差异逐条明确核验），遵循 `docs/context-management.md` 的排除、交接与临时恢复语义。
- [ ] 05B 省略附件零解析、同轮重复测量命中轻量内存去重，且未引入任何磁盘派生缓存；05C 保持纯全量编译（未启动跨轮 `PromptEpoch` 状态机）。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*Context*Test' --tests '*CompressionSummaryTest' --tests '*TransformNewPartsTest' --tests '*VisualTextPdfBookTest'
./tools/fast-check.sh pre-push
```

触及 `:document` 等模块时追加对应单测。回退时可禁用轻量内存去重，保留确定性全量编译与历史不改写保证，不恢复已移除的旧 RP 改写链。

### 最新交接

- 最近完成 / 提交：无。
- 范围裁定：必做项锁定为“移除 4 类旧 RP 改写链 + System 8 个静态变量 + 确定性全量请求编译通过黄金快照”；不做磁盘派生缓存，跨轮 `PromptEpoch` 增量拼接默认不做。
- 下一步：对照 00 请求黄金样本与现有 `ChatRequestFactory`，先补历史双花括号原样保留与 System 8 变量单测，再断开 4 类旧 RP 执行链。
