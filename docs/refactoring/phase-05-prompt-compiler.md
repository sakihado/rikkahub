# Phase 05 · 上下文投影与确定性请求编译

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md) · 对照：[00 请求样本](phase-00-baseline.md)、[04 会话投影](phase-04-acp-backend.md)

**当前批次：05A · 等待前置验收。** 默认在 04 后；ACP 若已获准暂缓，只保留共同的可见性边界，不造空的外部协议适配器。

## 1. 范围与源码入口

目标：从现有工厂演化 `LocalModelPromptCompiler`，使请求的有效历史能解释，代码与思考签名不被改写，重复派生成本可测。先消除历史污染，再优化附件与前缀。**不改写**五条 Provider 请求传输、现有水位算法或 Room 消息；不删除整套旧 UI，不承诺特定供应商命中率。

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

## 3. 05B · 附件重复派生

**MUST**：数据库保留原始 `Document` / `Image` Part，派生结果不是原件。先量化多步与重复预算测量中的解析次数，再复用原缓存或实现最小 `DerivedAttachmentCache`。对 PDF、DOCX、EPUB、OCR 和视觉书区分能力模式。相同输入同轮可共享成功结果；被省略内容不触发解析。

**SHOULD**：`AttachmentCacheKey` 覆盖 `sourceUri`、大小、最后修改时间、解析器版本、能力模式、OCR 模型和提示哈希、视觉规格、转换器版本，以及其他实际影响结果的输入。元数据不可信时使用稳定内容指纹或放弃跨轮复用，不按 URL 单独命中。切换模型/配置、同 URI 内容替换、失去读取权限时验证失效。并发请求去重，失败/取消不发布半成品。

**MAY**：内存 LRU 不足再增加 `cacheDir/derived/` 容量限制、原子发布和淘汰；敏感结果有清理范围，不进入备份。缓存丢失应只增加计算，不改变消息和权限。远端文件句柄有效期与本地解析缓存分开。

## 4. 05C · 稳定前缀的行为与可选优化

四个处理步骤为**投影 → 附件派生 → 稳定前缀 → 动态尾部**。下表是请求内的位置，不是四个新存储层。

| 区域 | 内容 | 规则 |
| --- | --- | --- |
| 0 System | 已静态展开的提示、周期初记忆、工具静态说明、发行版/shell/挂载基础契约 | 不混入 cwd、每步 AGENTS.md 或易变授权 |
| 1 置顶视觉书 | 必要时在 System 后生成合成 USER 消息 | 去重、有稳定内容与位置，不持久化该合成消息 |
| 2 已冻结历史 | 有效交接与已稳定的历史单元 | 有效周期内只追加；同一助手消息中尚会变动的工具状态不能提前冻结 |
| 3 动态尾部 | 当前工作目录、指令内容或变更、有效宿主权限、新记忆提示、跨天日期变化、当步 Notice | 在协议合法的最后位置加入，不拆开调用与结果，不破坏签名链 |

**MUST**：相同稳定输入在同一有效周期生成相同的可缓存前缀；环境尾部变化不得改写已冻结字节。模型/Provider 模式、工具集或 Schema、系统提示、工作区基础契约、视觉书、分支/编辑/排除、交接、裁剪或恢复引起有效历史变化时重算相关边界。删除敏感记忆、撤权不能为了缓存继续暴露旧内容。安全和线协议优先于缓存。

**MAY**：仅当确定性全量构造仍有实测成本时，引入跨轮内存 `PromptEpoch`、`FrozenPrefixBuilder` 增量索引、`EphemeralTailInjector` 或按能力设置缓存断点。用同一冻结输入对照全量构造的实际请求前缀字节；不一致回到全量路径。区分本地构造耗时、前缀一致性与服务端命中三种证据。

## 5. 验收、回退与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **05A 必验**：[E2E-CTX-003](acceptance.md#e2e-ctx-003) 对照 00C；[E2E-CTX-001](acceptance.md#e2e-ctx-001)、[E2E-CTX-002](acceptance.md#e2e-ctx-002) 验证排除、交接和临时恢复。先跟踪再发起，单步请求结束立刻取证。不得把后一轮快照当作前一轮输入。
- **05B 必验**：[E2E-ATT-001](acceptance.md#e2e-att-001)，核对恢复后的原件和模型实际表示。附件解析次数仍用可控计数器。
- **05C**：稳定前缀相关改动复用 [E2E-CTX-003](acceptance.md#e2e-ctx-003) 观察结构；历史花括号、系统变量、签名和字节稳定性仍需离线请求对照。诊断视图没有原始请求，不能据此声称缓存命中。

### 独立检查与收口

- [ ] 八个变量只在 System 指定文本展开；历史含 `{{ ... }}`、正则、代码、工具结果、签名和附件，发送/编辑/续跑不被改写。验证日期切换、cwd、指令、记忆变化与明确失效。
- [ ] 同一长轮重复预算测量及工具循环仅做必要派生；省略零解析、切模型重派生、文件变化与取消无脏命中。记录冷/热路径计数和固定输入下的耗时。
- [ ] 五类请求、账户适配、压缩、截断、多步思考、媒体保存及上下文场景离线对照。主动移除 RP 导致的预期差异逐条批准，不重录全部黄金文件掩盖变化。按 `docs/context-management.md` 验证切分支、临时恢复和硬预算失败。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*Context*Test' --tests '*CompressionSummaryTest' --tests '*TransformNewPartsTest' --tests '*VisualTextPdfBookTest'
./tools/fast-check.sh pre-push
```

新增编译器/缓存测试接入门禁；触及 `:document` 等模块追加对应任务。回退先禁用增量前缀，再禁用派生复用，保留正确的全量编译、原件和历史不改写保证。不把已移除的 RP 改写作为失败降级。

### 最新交接

- 最近完成 / 提交：无；实际偏差及测量：尚无。
- 待确认：跨轮缓存、磁盘层、断点优化是否有足够实测收益。
- 下一步：以 00 的请求样本和当前投影为对照，先写历史原文与默认八变量测试，再逐项断开执行路径。
