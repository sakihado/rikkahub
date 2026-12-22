# Phase 01 · 配置安全、脏节点持久化与 Web 脱敏

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[00 基线](phase-00-baseline.md) · 下游：[02 执行内核](phase-02-turn-engine.md)

**当前批次：01B 简化真机验收待执行 → 随后推进 01C（01A、01B 已完成代码现状保留不返工；01C 仅做 Web 设置出口最小白名单脱敏与哨兵测试）。** 01A.1 隔离损坏专项按维护者决定暂缓。见[最新交接](#最新交接)。

本阶段三个问题独立提交、独立验收。配置安全必须先于任何设置格式变化；01C 不等待凭据物理迁移。若维护者要求紧急处理暴露面，可独立提前交付 01C 并留下证据。

## 1. 范围与源码入口

目标：损坏可救、正常设置不丢，工具步只写必要节点，浏览器只收到必要信息。**不做**完整 Vault、Backup v2、执行引擎、工具注册表、SSE 协议升级或历史功能删除。不以本阶段的存储优化冒充 02 的预览隔离。

以下相对 `app/src/main/java/me/rerere/rikkahub/`，测试在对应 `src/test` 包。开工按批次完整阅读，不必一次读完三条链。

| 批次 | 入口 → 必须追踪的出口 |
| --- | --- |
| 01A | `RikkaHubApp.kt`、`data/datastore/PreferencesStore.kt`（类名 `SettingsStore`）、`SettingsFields.kt`、`SettingsNormalization.kt`、`migration/`、`data/model/Assistant.kt`、`data/ai/tools/local/LocalToolOption.kt`、`ui/activity/SafeModeActivity.kt` → `data/sync/BackupManager.kt`、`PendingRestore.kt` 与所有直接 DataStore 写入。 |
| 01B | `service/ConversationSession.kt`、`ChatService.kt` 的 `conversationStore`、`loadConversation`、`runTurn`、`SessionContext.kt` → `data/repository/ConversationRepository.kt`、`data/db/dao/{ConversationDAO,MessageNodeDAO}.kt`、对应实体、`data/db/fts/MessageFtsManager.kt`、`data/ai/history/ToolOutputStore.kt`、`data/model/ConversationFork.kt`。 |
| 01C | `web/WebApiModule.kt`、`web/routes/{EventsRoutes,SettingsRoutes,ConversationRoutes}.kt`、`web/dto/WebDto.kt`、`data/datastore/Settings.kt`、AI 的 `ProviderSetting.kt` → `web-ui/app/services/events.ts`、`stores/hooks/use-settings-subscription.ts`、`types/settings.ts`、实际设置消费者。 |

## 2. 01A · 先护住原件，再切换解码

### 01A.1 文件生命周期（MUST）

现状有两条不同失败路径：`ReplaceFileCorruptionHandler` 可能先以空 Preferences 替换原文件；JSON 解码失败才可能走到 `halt(1)`。只删后者或只拦截 `update()` 都不够。复核恢复发生在 DataStore 初始化之前的时序，禁止并开两个实例操作同一文件。

1. 在可能修改原件的恢复、迁移或损坏处理**之前**，对已有 `settings.preferences_pb` 制作可还原的原始字节快照。SHOULD：在 `noBackupFilesDir/settings-snapshots/` 同目录临时写、完整性检查后原子发布；限制份数/空间、只允许应用访问，不记正文或凭据，不用空文件覆盖最后的有效快照。原件不存在的真实首启和 I/O 失败要区分。必要快照失败则停止破坏性操作。
2. 将加载、可写、只读故障、显式恢复区分开。整体不可解析、迁移失败、读取重试耗尽等进入可见的只读恢复界面，保留原因与恢复/重置选项；不自动替换为空，不 `halt`。`awaitLoaded()` 调用方必须能得到真实值或可处理的失败，不能永久等待、误用 `Settings.dummy()`，也不能让默认助手配置被绑定回旧会话。
3. 加载前排队更新仅在真实设置可写后执行。统一保护 `update`、持久化锁内的最终写入、`incrementLaunchCount`、`setLaunchCount`、后台续期和其他直接 `edit`。只读时无隐式持久化，不向用户显示“已成功保存”；明确授权的恢复入口单独处理。保留正常输入即时生效、慢写合并、调用者取消后完成有效提交的原语义。
4. 用户选择恢复或重置后，先校验候选，再按已有启动恢复机制切换；失败仍可再次救援。测试恢复过程中重启和坏快照，确认迁移幂等。不能把用户主动重置等同于读取失败自动重置。

### 01A.2 字段与实体容错（MUST）

- 先判断顶层和列表结构能否可信解析。Provider、Assistant、Search、MCP 各列表逐元素解码，保留健康项的 UUID、顺序与关联；隔离坏项原始数据或可定位的受保护备份，提示损坏范围。不能因一次正常写入就失去抢救来源。全坏、选中项丢失、归一化补默认项时，防止默认项静默取代原数据或改变权限。
- `Assistant.localTools` 从 `JsonArray` 逐项解析，挂接 `LenientLocalToolOptionListSerializer` 或等价实现。已知 `@SerialName` 正常保留；未知 `type` 不执行、不炸掉整个助手。保留空数组与缺字段原有区别。测试 `javascript_engine`、`screen_time`、`calendar` 和未来未知类型混排。03 再引入字符串集合，不在这里删除旧类型。
- 保持 App `utils/Json.kt` 与 AI `util/Json.kt` 的未知字段兼容。检查运行态读取、旧版迁移和备份导入；不能只修设置页。捕获取消与普通解码错误分开，禁止吞掉协程取消。

**验收**：用临时目录与伪凭据验证首启、正常升级、坏 protobuf、坏字段 JSON、单条坏项、未知工具、读失败、备份失败、启动计数并发、慢写和恢复重启。断言原件字节/快照可恢复、只读期写入次数为零、界面可进入且不会误启后台服务。复用 `SettingsStoreTest`、`SettingsFieldsTest`，另补启动集成验证。回退时保留快照和只读保护，不能把已知坏文件交还旧自动清空路径。

## 3. 01B · 从整会话删插到增量写入

> **已完成现状与熔断说明**：01A 与 01B（01B.1–01B.2b，截至 `e7f50f4b`）代码及本地门禁测试已落地，**保留现有代码现状不返工**。同时按总纲 §0 复杂度熔断原则，01B 现有存储、FTS 待办与引用清理实现即为复杂度上限，后续阶段严禁再扩写引用 GC、新增持久化清理日志或跨进程补偿状态机。

### 01B.1 对比与事务

基线 `updateConversation` 删除并重插**该会话**所有节点；`indexConversation` 已按消息差异更新 FTS，但每次仍读取、比较整会话索引。先用操作计数证明成本，不把它描述为每步重建全库。

**SHOULD**：从现有 `ConversationStore.write(previous, current)` 演化出 `ConversationPersistence.saveDelta(previous, current, reason, includeFtsIndex)`。`PersistReason` 区分工具步、终态、用户动作与恢复，`PersistResult` 至少标识 `committedNodeIds` / `removedNodeIds`。序号若在这里产生，必须与 07 的版本域一致，不能维护两个互不相关的提交号。先抽可单测的差异计算，再接 DAO，最后分离索引和清理时机。

- 在 `writeMutex` 内取得最新状态，保持 `prepareWrite → bindConfig/fillModelSnapshots → write` 顺序和新空会话不落盘规则。`previous` 取最后成功写入/可信加载的 `lastWritten`。只在主事务成功后推进，写失败不前移；保留按列更新、`incarnation` 与 `replace` 的保护。避免挂起期间持有会话 monitor 或反向获取锁。
- 按节点 ID 建旧索引。新增、位置变化或持久字段变化才写；引用相同可快跳，引用不同先判断是否只是无效复制。`selectIndex` 属于持久字段，收藏由收藏表管理。`finishGeneration()` 当前会复制每个节点，不能只靠 `!==` 让终态退化成全部重写。保留 `replaceLoneSurrogates()`、摘要列、`context_state` 和 `nodes = "[]"`。
- 会话头、脏节点 UPSERT、按会话限定的 ID 删除及对应 `deleteNodeFavorites` 清理应在同一主事务内一致完成。注意父行替换触发外键级联；不允许用删除父行再插入来模拟更新。分批处理大 ID 集合。无可信基线、首次插入、分叉和恢复使用明确的全量路径。加载曾跳过损坏节点时，不能把未知磁盘行当成用户删除。

### 01B.2 同步屏障与延后工作（MUST）

| 时机 | 必须发生 | 不允许 |
| --- | --- | --- |
| `onCheckpoint` | `includeFtsIndex=false`，同步写头与脏节点，核对目标消息/分支，成功后才返回和调用 `onDurableStep` | 排队后立即返回、每步 FTS 扫描/附件 GC、失败后仍执行工具 |
| 结束、失败、取消、用户编辑/删除 | `includeFtsIndex=true`，持久化最终状态，补齐 FTS，按引用差异清理孤立文件与归档 | 仅因节点 ID 集合未变就漏掉同一节点内的分支删除 |
| 重启与重试 | 即使尾消息已标 `COMPLETED`，仍能发现或幂等修复未完成的索引/清理 | 只看 `recoverInterruptedTurn()` 是否改变对象，或只靠内存脏标记 |

`latest === lastWritten` 只证明正文可能无须再写，不证明索引和清理已完成。**SHOULD**：选择可恢复的待办标识或幂等对账策略，并验证崩溃窗口。不要为跳过 FTS 牺牲可恢复性。区分“主事务失败”和“事务已提交但派生工作失败”，后者不能触发工具重放。跨 checkpoint 保留待清理引用，提交后再核对分叉、未选分支、队列、提交中附件及其他会话；不确定时保留文件。

### 01B.3 必测对照

- 固定长会话，重复更新同一末节点：每次只写该节点和必要头信息；无变更不重写；终态无全量复制写放大。记录前后删除/插入/更新行数、FTS 调用、序列化次数，不承诺耗时比例。
- 中间插删导致 `nodeIndex` 平移，切分支、改标题、删除最后分支、同节点删附件、收藏和分叉归档单独验证。对比重开后的完整消息语义与搜索结果。
- 注入主事务失败、提交后断进程、索引失败、GC 重试、并发删会话。主事务失败不能推进基线；重启不重复派发；`outcomeUnknown` 仍有效。纯 JVM 验差异与时序，真实 Room/SQLite 验事务、级联与索引；不能只用 Fake 证明 SQL。

**回滚**：保留已验证的全量持久化路径作为短期退路，先补偿未完成索引和引用核对，确认新旧写入结果一致；不能恢复定时异步 checkpoint。

## 4. 01C · Web 设置出口最小白名单脱敏（MUST）

**范围收敛**：01C **只做 Web 设置出口的最小白名单脱敏与哨兵测试，不涉及凭据存储重构、DataStore 拆分或 Vault 迁移**（底层凭据隔离留待 Phase 08 按需决策）。

- 基线 `EventsRoutes.kt` 的 `/api/events` 直接编码完整 `Settings`。按 Web 前端实际消费者建立**最小白名单 DTO**，仅输出必要的模型、助手、搜索/MCP 可用开关和显示信息；API Key、OAuth 令牌、Vertex 私钥、自定义鉴权头、搜索/MCP/语音/媒体/同步/代理密钥与 Web 访问口令等一律不序列化出境（仅按需提供布尔型“已配置”状态）。若存在 Web 设置写入口，避免将脱敏占位符回写覆盖真实凭据。
- 编写确定性**伪密钥哨兵测试**：在包含全类伪密钥的 `Settings` 样本下，断言 `/api/events` 快照/更新及设置相关 REST 响应体中零伪密钥子串泄漏，并同步 `web-ui` 类型检查通过。回滚只能停用受影响出口或保持最小响应，不能恢复全量 `Settings` 广播。

## 5. 验收与交接

### 阶段真机验收（按适度工程原则简化） · [抽检手册](acceptance.md)

- **01A（已完成）**：`24df09bd` 候选包已完成正常升级与 [E2E-DATA-001](acceptance.md#e2e-data-001) 旧分支/消息回读确认；01A.1 隔离损坏恢复实机专项按维护者决定暂缓。
- **01B（简化收口标准）**：**先备份升级前数据，再安装当前候选包（`e7f50f4b`），验证正常升级启动（Room 36→37 自动迁移）、旧会话查看、普通发送与消息搜索可用即可收口**；不再要求逐卡执行 `E2E-MSG-001` / `E2E-ARC-001` 或实机故障注入。
- **01C**：以 L2 伪密钥哨兵测试 + `./tools/fast-check.sh pre-push --with-web` 为核心门禁；Phase 01 整体收口时在浏览器顺带确认页面连接与选助手/模型正常即可。

### 独立检查与收口

```bash
./tools/fast-check.sh app --tests '*SettingsStoreTest' --tests '*SettingsFieldsTest'
./tools/fast-check.sh app --tests '*Conversation*'
./tools/fast-check.sh web
./tools/fast-check.sh pre-push --with-web
```

补跑实际新增的损坏、DAO、索引与 Web 测试，按总纲检查它们进入默认门禁；01A/01B 独立收口未碰 Web 时用 `pre-push`。记录真实文件、Room 和浏览器验证结果。缺必验环境不得以类型检查顶替。

### 最新交接

- **当前状态**：01A 代码与正常升级实机验收已完成（`24df09bd`，01A.1 隔离损坏恢复专项按维护者决定暂缓）；01B（脏节点增量写、Room 36→37 延迟 FTS 标记与引用清理）代码及本地 `pre-push` 727/727 测试已在 `e7f50f4b` 收口并触发候选包构建。历史子批次细节查 `git log`。
- **关键决策与偏差**：按总纲 §0 适度工程与复杂度熔断原则，01A 与 01B 已落地代码保留现状不返工，但后续阶段不再扩写引用 GC 或辅助持久化日志；01B 实机验收与 01C 范围已同步降级收敛。
- **回退注意**：安装 `e7f50f4b` 候选包前**必须先完整备份升级前数据**；库升至 Schema 37 后不可直接覆盖退装仅识别 36 的旧包。
- **待办 1（01B 简化真机收口）**：备份后安装 `e7f50f4b` 候选 APK，验证正常升级启动、旧会话查看、普通发送与消息搜索可用即可关闭 01B。
- **待办 2（01C 最小实现）**：在 `EventsRoutes.kt` / `SettingsRoutes.kt` / `WebDto.kt` 建立 Web 设置出口最小白名单脱敏 DTO，补齐伪密钥哨兵测试并通过 `./tools/fast-check.sh pre-push --with-web`（不动底层凭据存储）。
