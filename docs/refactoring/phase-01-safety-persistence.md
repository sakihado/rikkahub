# Phase 01 · 配置安全、脏节点持久化与 Web 脱敏

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[00 基线](phase-00-baseline.md) · 下游：[02 执行内核](phase-02-turn-engine.md)

**当前批次：01B 统一候选实机验收待执行（01B.1、01B.2a、01B.2b 代码与测试已收口并构建统一候选包；实机验收通过前不关闭 01B，01C 尚未开始）。** 01A.1 损坏专项仍按维护者决定暂缓。见[最新交接](#最新交接)。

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

## 4. 01C · Web 出口最小化（MUST）

基线 `EventsRoutes.kt` 的 `/api/events` 直接编码完整 `Settings`。按实际消费者建立**允许字段列表**，仅发布必要的模型、助手和显示信息。检查嵌套对象、自定义头、端点配置、错误与日志，不能只删除一个 `apiKey`。API/OAuth、Vertex 私钥、搜索、MCP、语音、媒体、同步服务、代理和 Web 口令等均不得明文返回。客户端只读“已配置”等状态；可写场景区分未改、显式清空和新值，不把脱敏占位符回写成秘密。

先用伪密钥哨兵覆盖首次快照、后续变更、重连、设置响应与错误，再同步 TS 和消费端。JWT 开关或访问网络范围不是泄密豁免。验证选助手/模型、搜索、MCP、草稿与订阅重连。回滚只能回到安全最小响应或停用受影响出口，不能恢复全量秘密广播。

## 5. 验收与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **01A**：在正常启动或完成明确恢复后，用 [E2E-DATA-001](acceptance.md#e2e-data-001) 对照旧记录；损坏只读态不能启动调试时，直接用启动/文件专项核对，不要求为跑卡退出保护。
- **01B 必验**：[E2E-MSG-001](acceptance.md#e2e-msg-001) → [E2E-DATA-001](acceptance.md#e2e-data-001)，另用 [E2E-ARC-001](acceptance.md#e2e-arc-001) 覆盖分叉后回读。观察者只证明可见行为；写入行数、主事务失败、延迟 FTS、删除与文件 GC 由独立计数、真实 Room 与文件验证。
- **01C**：浏览器实际订阅和敏感值哨兵必验；若影响 Web 对话联动，加 [E2E-WEB-001](acceptance.md#e2e-web-001)。调试对话不读取、更不回传真实凭据。

### 独立检查与收口

```bash
./tools/fast-check.sh app --tests '*SettingsStoreTest' --tests '*SettingsFieldsTest'
./tools/fast-check.sh app --tests '*Conversation*'
./tools/fast-check.sh web
./tools/fast-check.sh pre-push --with-web
```

补跑实际新增的损坏、DAO、索引与 Web 测试，按总纲检查它们进入默认门禁；01A/01B 独立收口未碰 Web 时用 `pre-push`。记录真实文件、Room 和浏览器验证结果。缺必验环境不得以类型检查顶替。

### 01A.1 交接

- 01A.1 / 基线 `e4d5df68`，提交标题 `fix(settings): protect original preferences and gate startup on validated recovery`。不变更设置格式、工具、Room、Web，不关闭 01。
- 写入口复核：`RikkaHubApp` → `BackupManager.applyPendingRestore` → `PendingRestore.apply` → `restoreBeforeInitialization`（设置和计数同一 edit）；恢复和普通首次读都可能先触发 V1–V5。Koin 后 `update` → `persistMutex` → `putSettings`（含 `ProviderAccountManager` 续期、安全模式字段重置），另有启动 `incrementLaunchCount` 和调试 `setLaunchCount`。其余 SharedPreferences 不是本文件。V3 原先把坏快捷消息列表清空，改为终止迁移。
- 红测：ARM64 PRoot `./tools/fast-check.sh app --tests '*SettingsStoreTest' --tests '*SettingsFieldsTest'`，21 项中唯一失败为加载前计数写入 2 次（应为 0）。不在旧 JVM 上触发 `halt(1)`。
- 改动：`SettingsRecovery.open` 先保护原件，再执行已有待恢复备份，等待真实 Store 加载后才交给 Koin。SHA-256 去重，私有同目录临时写、同步、复读校验、原子发布，保留最多 4 份非空快照，单份上限 64 MiB；超限或保护失败停止启动写入。V5 事务提交前校验，当前版本直接加载校验。取消单独传播，失败不再 `halt` 或自动清空。故障入口不依赖 Koin，显式确认后在独立候选副本迁移、校验，进程重启时再次核对摘要并原子消费；工作区文档入口在故障态不可用。
- 定向：首轮 35/35，扩展 `./tools/fast-check.sh app --tests '*SettingsStoreTest' --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest' --tests '*PendingRestoreTest' --tests '*PreferenceStore*MigrationTest' --tests '*ProviderAccountManagerTest'` 51/51，含临时真实 DataStore、候选损坏、慢写、取消与续期。包装器 `python3 -m unittest discover -s tools/tests -p 'test_fast_check.py'` 27/27。`tools/app-core-tests.txt` 与分支 CI 共用，新增 Store 和 Recovery 整类。
- 本地收口：抽出生产启动屏障并补充顺序回归，沿用上述扩展命令 52/52。无筛选 `./tools/fast-check.sh pre-push` 成功，App 实跑 257（含 Fields 7、Store 15、Recovery 8），AI `UP-TO-DATE` 339；JUnit 合计 596，失败、错误、跳过均 0。ARM64 默认不含 workspace，本批仅改 App、筛选及文档。`git diff --cached --check` 通过。CI 及候选交付以本提交 SHA 对应 Actions 为准，不替代装机证据。
- 回退：先停写，保留私有 `settings-snapshots/` 与原件，只能回到保留快照、只读门禁、禁自动清空的修订；不能把坏文件交给旧覆盖处理器。无需 Room/设置格式降级。
- 运行时：`f1cc3f66` → Actions `50889123107` 成功，arm64 Release 导出后维护者确认安装并重新授权。按 `f1cc3f66` 树内 `acceptance.md` 被动回读，Android `3.4.0`、standard、deepseek-flash，均无工作区。构建归属依维护者确认，非仅凭版本名。
- E2E-DATA-001 · PASS（限安装后 T01 对照 00C 已有分支与问答）：4 个节点共 5 条消息，同节点 A/0 选中、B/1 未选且 ID 不同，后续一问一答仍在，回复 COMPLETED。T03 补充：P 原文与旧回答识别码一致，ORIGINAL、未保护、未排除。两目标均无交接或维护项；历史轨迹末序号分别 21、18，不作本次重启证明。前后 idle、无排队或待审批，无调试动作、目标生成或清理，未改授权。
- 未覆盖：无 T04 归档对照，不外推归档或物理落盘。不得损坏真实用户文件。01A.2、01B、01C 未施工。
- L4 正常升级路径 PASS：维护者确认候选安装后启动正常，无异常闪退、明显长时间卡顿或误入恢复页；助手、服务商、模型选择和其他设置保留，历史聊天显示与日常操作正常。仅为当前设备与配置的用户观察。
- **维护者决定：本次跳过 01A.1 的 L4 隔离损坏恢复专项（已暂缓，未执行，不计 PASS）。** 维护者此前用最初版本成功恢复过配置。本次参考该历史经验、当前 JVM 文件回归及正常升级观察，不要求另装测试包或操作真实配置。历史版本与恢复路径未独立核对，不能据此证明 `f1cc3f66` 新增的损坏恢复流程已在真机通过。
- 遗留与重启条件：若出现配置损坏或恢复异常、改动快照或恢复切换逻辑，或维护者要求补验，再用隔离环境与伪配置检查原件字节、只读 UI、后台服务隔离、恢复/重置与再次重启。大设置启动等待未测量。
- 阶段收口时复核暂缓项，不据此将 01A.1 或 Phase 01 标为全部验收通过。

### 01A.2a 交接

- 01A.2a / 基线 `4ea38fd6`，提交 `b509d14b`。01A.2b 另批处理：四类列表涉及选中助手、搜索下标、模型和 MCP 引用以及内置项补齐，不在工具解码器中处理。
- 改前 `./tools/fast-check.sh app --tests '*SettingsFieldsTest'` 10 项中 2 项失败，均为 `future_tool` 无法多态解码，分别位于 Preferences 助手列表与迁移后的备份 Settings。两套 Json 均保留 `ignoreUnknownKeys`，它不能解决未知类型。
- `Assistant.localTools` 复用原列表编码，读取数组时逐项按原 sealed serializer 解码，只捕获单项 `SerializationException`，不吞取消。未知或畸形元素不进入 `LocalTools.getTools`；空数组和全未知不授予工具，缺字段仍为 TimeInfo；非数组拒绝解码。未变更执行、授权检查、工具 ID、QuickJS、读写锁或恢复时序。
- 原文边界：普通写回、备份重新编码仅含识别出的工具。已有文件靠 01A.1 启动前的私有轮换快照抢救，非永久保存；导入需保留原备份。备份单测覆盖迁移和 Settings 编解码，不等于真机 ZIP 恢复。回滚保留快照、只读门禁及源备份，撤销字段挂接与序列化器后未知类型将再次阻断加载。01A.1 隔离专项仍暂缓。
- ARM64 PRoot 定向 `./tools/fast-check.sh app --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest' --tests '*SettingsStoreTest' --tests '*PreferenceStore*MigrationTest' --tests '*PendingRestoreTest' --tests '*ProviderAccountManagerTest'` 实跑 56/56，零失败、错误、跳过。含 Fields 10、Recovery 9，新增 4 项均在 JUnit；临时真实 DataStore 从 V2 迁移、普通修改、重开后仍有原始字节快照。两类均已在 CI 共用默认筛选内。
- 补充非法容器意外解码时的失败诊断后，无筛选 `./tools/fast-check.sh pre-push` 通过：App 实跑 261，AI `UP-TO-DATE` 339，JUnit 共 600，失败、错误、跳过均 0。ARM64 默认不含 workspace。未改资源、Web 或其他模块。
- 主线接续：旧分支 `b509d14b` 未取得独立 CI 结果。`main` 的 `41034453` 包含该提交，配置代码与测试未变，移除了上游应用更新检查；Run `50967813912` 测试及 ARM64 打包成功。维护者确认正在使用移除更新检查的版本，未独立核对安装包 SHA，未重跑 E2E-DATA-001。
- `6003f645` 精简交付流程，未改 App；Run `50969898380` 为 `verify`，测试成功、打包按设计跳过。无需追补旧分支构建，也不把此次验证当成新装机。

### 01A.2b-1 交接

- 01A.2b-1 / `main` 基线 `f68d7c21`，提交 `706e4f33`。按风险拆分：搜索可按原位置映射，MCP 按 UUID 收窄；助手或模型丢失时 `ConversationConfig.kt` 会回退甚至重绑旧会话，不能沿用跳过坏项的策略，留给 b-2。
- 启动、V5 提交前校验、恢复候选和备份暂存共用 `SettingsServiceLists`。V1 保留畸形元素及位置；健康项顺序与 ID 不变，归一化清除无效 MCP 关联。非空列表全坏、结构不可信、搜索选中项丢失或坏 MCP 与健康项同 ID 时拒绝载入/导入，不切默认服务。启动提示只报类别和数量。
- 本机保留 01A.1 私有轮换快照。备份暂存固定生成 ID；安装前将坏项按原下标保留在 `noBackupFilesDir/backup-restore/isolated-services.json`（最近一次部分导入尝试的 JSON 元素，不是原 ZIP 字节，仍需保留源备份），不进入运行态或常规导出。隔离写失败中止安装；恢复取消传递并保留事务日志供重启续装。空对象、仅未知字段或启动次数无效的备份拒绝暂存，旧备份缺计数仍按 0。
- ARM64 PRoot 红测：`./tools/fast-check.sh app --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest'` 最初 22 项失败 2（普通搜索首项 null、V1 MCP 非对象）。修复本机路径后单独复现备份整表解码失败；扩展至 26 项失败 3（混排、异常日志、取消包装）。首轮扩展回归 64/64；补充未知顶层和迁移前原项断言，Recovery 14 项再现 2 项失败。
- 修复后定向 `./tools/fast-check.sh app --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest' --tests '*SettingsStoreTest' --tests '*PreferenceStore*MigrationTest' --tests '*PendingRestoreTest' --tests '*ProviderAccountManagerTest'` 实跑 65/65。无筛选 `./tools/fast-check.sh pre-push` 通过，App 实跑 270（Fields 13、Recovery 15 新增共 9 项逐名核实），AI `UP-TO-DATE` 339，JUnit 共 609，零失败、错误或跳过；ARM64 默认不含 workspace。主线 `verify` Run `50974810021` 测试成功，按设计跳过打包。临时真实 DataStore、暂存文件和恢复事务不等于 Android ZIP 导入、启动提示或真机验收，本批未运行这些专项。
- 回滚：保留只读门禁、快照及隔离文件；已发布暂存先按本版安装或明确处置，不让旧版清理尚未转存的坏项。撤回逐项读取将使混合坏项再次阻断载入，不可退回自动清空。

### 01A.2b-2 交接

- 01A.2b-2 / `main` 基线 `706e4f33`，提交线索 `fix(settings): guard conversation bindings during partial assistant and provider recovery [apk]`。与 01A.2a、b-1 合并为一个运行时验收候选，Phase 01 仍施工中。
- 复用 `SettingsServiceLists` 在归一化前逐项读取，保留健康项 UUID、顺序、工具和有效关联。全坏、选中助手丢失、损坏服务商身份或模型列表不可信、与健康项或内置项冲突、受损模型仍被全局槽位或任一助手选用时停止自动隔离。未设置的模型槽本身可能是随机 UUID，不能把每个缺失的全局 ID 当成损坏。V3 不将损坏助手的旧快捷消息提升为全局消息。原件仍靠启动前私有轮换快照，部分导入另保留源位置对应的迁移前元素，仍需保留源备份。
- `ChatService.loadConversation` 会立即持久化 `bindConfig` 的回退，因此不改变正常删除与聊天行为，改在受损时核对 `ConversationEntity` 的助手和固定模型。沿用只读 SQLite 配置和非删除型损坏处理；旧 Schema 5 之前按原默认助手、27 之前按无固定配置读取，不取消息或标题。仅助手/服务商部分隔离需要这次扫描；对应类别有无法解析或未能确认的旧引用时宁可拒绝，可能包含历史上已主动删除的项。读取失败不放行。无新写锁、Room 迁移或请求分支。
- 本机 V5 提交前、实际加载与快照候选均核验；导入先查暂存库（仅设置导入查现库），重启在文件移入后、写设置前复查最终库，失败走原事务回滚，取消保留日志。旧会话引用冲突须恢复完整来源，不以其他助手或服务商代替。
- ARM64 PRoot 红测 `./tools/fast-check.sh app --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest'`：32 项失败 4，接入共享解码后剩 2（旧快捷消息混入全局与暂存）。再补旧会话与暂存后新增引用，34 项失败 2；接通只读核验后扩展定向 84/84。
- 追加边界测试，88 项中 2 项失败：空/无关助手对象得到新身份和默认工具、隔离材料缺失仍可安装。后者外层通知退出码与 Gradle 不一致，按 `BUILD FAILED` 和 JUnit 失败记录。修复：拒绝无可识别字段的助手；新部分导入在私有暂存目录保存 `isolation.sha256`，启动先核对设置与隔离材料摘要，再移动文件。摘要复用原快照算法，不改变快照、正常设置或导出格式，不是来源认证。V2–V5 的旧迁移兜底仅捕获数据异常，不吞取消。
- 修复后定向 `./tools/fast-check.sh app --tests '*SettingsFieldsTest' --tests '*SettingsRecoveryTest' --tests '*SettingsStoreTest' --tests '*PreferenceStore*MigrationTest' --tests '*PendingRestoreTest' --tests '*ProviderAccountManagerTest' --tests '*ConversationConfigTest'` 实跑 88/88，失败、错误、跳过均 0；Fields 18、Recovery 20，两类新增各 5 项逐名核实。包含真实临时 DataStore 拒绝迁移、候选不发布、首次写后原件可取、暂存失效与取消重试；会话引用由合成行注入。
- `./tools/fast-check.sh :app:compileGithubDebugAndroidTestKotlin` 首次失败，拦住集成检查。基线 `ConversationRepositoryLoneSurrogateTest` 构造器漏传 `toolOutputStore`，仅为该夹具补 `ToolOutputStore.inDirectory`，随测试临时目录清理；生产 `ConversationRepository` 与归档逻辑未改。
- 补齐夹具后 Android 测试源码编译通过（未装机执行）。无筛选 `./tools/fast-check.sh pre-push` 通过：App 实跑 280、AI `UP-TO-DATE` 339，JUnit 共 619，失败、错误、跳过均 0，10 项新增逐名命中。本机 ARM64 默认不含 workspace；未改 Web、资源或其他模块。
- 独立本地 SQLite：按仓库 1–36 版 `ConversationEntity` 建表语句建立临时内存库，分别插入合成行，`PRAGMA query_only=1` 下按相同列规则核对投影，36/36 内容符合预期、查询前后写入计数不变。不是 Android 驱动/WAL、Room 迁移或真机 ZIP 的执行证明。
- 回滚：先让本版处理或明确处置已发布的部分恢复，保留原备份、快照、隔离材料、失败目录与只读门禁。再回退本批至 `706e4f33`；混排将重新阻断载入，不会自动找回已隔离项。不可交给会忽略新核验或清理暂存数据的旧版直接续装。
- 候选交付：`24df09bd76fa7d895c6b3728e5b44e30fbb79763` → 主线 `release` Run `50982059372`，`Unit Tests`、`Build APKs (arm64)` 均成功。`rikkahub-apks` 中未签名 Release 已导出为 `Download/RikkaHub/RikkaHub-01A-24df09bd-arm64-v8a-release-unsigned.apk`，与 CI 原件逐字节一致，17,536,522 字节，SHA-256 `e2908a95f066bcce3ee1f9638a5cc288f0418e002771154a1cdb332c34a4430c`（签名前）。`me.rerere.rikkahub`，`3.4.0` / `202`，`arm64-v8a`。不以同名版本或后续文档 HEAD 认定安装来源。

#### 01A 统一候选实机验收 · 2026-12-22（UTC+8）

- 维护者确认用上述 `24df09bd` 导出包签名、覆盖安装并重新打开。Android 真机，`3.4.0`，standard / `deepseek-flash`，两目标均无工作区。按手册 `f68d7c21`，重新定位已授权的 T01、T03，仅用 `debug_sessions`、`debug_conversation`、`debug_read` 和 `debug_trace` 被动观察。安装已完成，使用 01A.1 留存的同批 00C 合成消息回读作对照，不是紧邻升级前新采样。
- **E2E-DATA-001 · PASS（限 T01 旧分支、问答与有效上下文）**：仍为 4 节点、5 条消息。A/0 选中、B/1 未选，同节点、不同消息；后续一问一答仍在，回复 `COMPLETED`。T03 补充对照：5 节点、5 条消息，P 与旧回答识别码一致，`ORIGINAL`、未保护、未排除。两目标的节点和消息 ID、顺序、可见正文、选择、`branchVersion` 及选中消息的 `context.version` 均与旧记录一致；无截断、交接或维护项。未复跑请求投影。
- 卡片合计 PASS 1 / FAIL 0 / BLOCKED 0 / INCONCLUSIVE 0。历史末序号 T01 为 21、T03 为 18，本次无新增事件、调试动作、请求或轮次。目标生成及工具调用预算与实耗均为 0，调试模型费用未知。前后均空闲，队列空且未暂停，无待审。未改样本或授权，无需清理。
- **L4 正常升级路径 PASS**：维护者独立确认启动、助手/服务商、模型选择、搜索/MCP 配置、历史聊天及分支均正常。仅限本机正常升级；不证明隔离故障路径、实际请求路由或数据库物理落盘。
- 未验：无升级前 T04 合成归档对照；新增 `BackupManagerTest` 仅编译，隔离 Android ZIP/数据库引用、隔离提示和大配置启动耗时仍待实测。候选新增引用校验并复用快照摘要，未改原子切换。01A.1 损坏恢复专项按原决定暂缓，不计通过，阶段收口复核；勿损坏真实配置。
- 保留合成对照，回滚边界同上。维护者随后确认启动 01B。

### 01B.1 交接

- 01B.1 / `main` 基线 `840aa20b`，提交线索 `perf(storage): persist dirty conversation nodes and acknowledge the main transaction`。仅切主写入；01B.2 派生工作、重启补偿与真机验收未完成。未改 Room Schema、消息格式、Agent 循环或 Web。
- 写入口：`ConversationSession.flush` 在 `writeMutex` 内取最新值，沿用 `prepareWrite` → 绑定配置及补模型快照 → `ChatService.conversationStore`。`commitContext`、同步 `onCheckpoint`、终态和普通变更仍使用该路径。按列编辑、空草稿、`replace` 和 `incarnation` 的边界保留。分叉（先复制归档）、Chatbox/DeepSeek 导入和调试新建走整批插入；中断恢复对加载到的已知节点全写。
- 基线与红测：ARM64 PRoot，固定 512 节点、5 次只改同一末节点、一次无新增内容的 `finishGeneration()`。`./tools/fast-check.sh app --tests '*ConversationNodeWritesTest'` 使用原全量编码算法，6 项中 5 项失败。将会话每次写入的前后快照交给节点编码器，旧计划删除/插入/更新/编码为 3072/3072/0/3072，新计划 0/0/5/5。追加用例后与 `*ConversationSessionTest` 首轮 36/36。`*ConversationSessionTest` 单跑再现主提交后报错仍沿用旧基线、首次提交未确认：30 项中新增的 2 项失败。
- `planNodeWrites` 依据 ID、位置、选择与所有分支的消息值判断；忽略收藏和仅请求期的 `isSynthetic`，不把终态等值复制当脏节点。仍按 `JsonInstant` 编码并处理落单代理字符；头保留 `nodes = "[]"`、`preview`、`context_state`。头和节点更新核对影响行数，新增冲突中止；移除仅限基线已知 ID，限定会话，每 500 个连同收藏在同一主事务处理。35→36 可能留下位置缺口，旧最大位置与基线不符时全写已知节点，绝不整会话清表。此检查不是全库完整性校验。
- 主事务开始前检查取消；在写锁内保护提交及确认，成功才推进 `lastWritten` 和 `existsInDatabase`。索引和文件清理仍同步执行，出错继续上抛；同进程干净 `flush` 能重试维护而不重写正文，`replace` 清除旧待办。此处只解决基线问题，内存待办不能跨进程，也不能完整追踪多次失败之间的全部临时引用。
- 独立 SQLite：用 Schema 36 原建表/索引及 KSP 生成 SQL 在 Python 临时内存库开外键、行触发器，回放上述负载（非 Android Room 运行）。旧路径实删/插各 3072 行，新路径仅更新 5 行，两者均更新头 6 次，各步内容与顺序符合预期。另验 1201 行分批移除与收藏、异会话 ID 冲突、第三批收藏删除失败回滚、父行删除级联及外键检查。FTS 仍每次主写后调用，非整库重建；未测真实分词和耗时。
- 补验：临时 SQLite WAL 文件库逐步关闭重开 5 次，检查缺口后追加、切分支、删除首个分支与中插、中删、保留未识别原行，头字段、顺序、内容及 `integrity_check` 一致。只验证 SQL 和合成数据，不等同于 Android 驱动、Room 对象重建或真实进程中断。
- `./tools/fast-check.sh app --tests '*Conversation*'` 首轮 128 项中 1 项旧回归失败：协程边界复制了写入异常，原 `assertSame` 未改；改为在不可取消区带回 `Result` 并立即 `getOrThrow()`。复跑 128/128 实跑通过，覆盖取消期间确认提交、替换丢弃旧待办和 `outcomeUnknown`。`./tools/fast-check.sh :app:compileGithubDebugAndroidTestKotlin` 成功；5 条新 Room 事务用例及原代理字符夹具仅编译，未装机执行。
- `python3 -m unittest discover -s tools/tests -p 'test_fast_check.py'` 27/27。无筛选 `./tools/fast-check.sh pre-push` 成功，App 294 实跑、AI `UP-TO-DATE` 339，共 633，失败/错误/跳过均 0。`tools/app-core-tests.txt` 新增 `ConversationNodeWritesTest`，10 项及 `ConversationSessionTest` 新增 4 项在定向和默认报告逐名核实。本机 ARM64 默认不含 workspace。主线 `ba2b56c3` → [Run 50993272090](https://github.com/sakihado/rikkahub/actions/runs/50993272090)（`verify`）成功，`Unit Tests` 通过，`Build APKs (arm64)` 按模式跳过。
- 回退：同结构下可对可信基线启用 `rewriteKnown = true` 全写已知节点，保留限定删除、收藏事务、冲突中止及同步屏障；不能恢复跳过坏行后清空该会话全部节点的旧写法。先核对未完成索引及引用，不确定的文件保留，不重放工具。
- 下一步 01B.2：先做工具步、终态与崩溃重启的失败对照。上述 6 次保存仍进入 6 次维护钩子（JVM 计数，不是 Android FTS 实测）；引入写入原因、提交结果和可重启补偿，核对 checkpoint 分支身份；再分离 FTS 与附件/归档清理，复查旧分支、队列、提交中附件、草稿及其他会话。未实现前不提前关闭同步维护。01B 统一候选再验 E2E-MSG-001 → E2E-DATA-001、E2E-ARC-001 与独立 Room/文件证据，不复用 01A 的装机结论。

### 01B.2a 交接

- 01B.2a / `main` 基线 `c3ab4b66`，提交 `3fadf0d5`（审查补丁 `6b0c0d29`）。范围限同步屏障、索引延后和补偿；不是 01B 全部验收。维护者已同意 Room 36→37 并要求装机前备份。本批不发 APK，不动实机库。
- 保留 AgentLoop 单收集器 `MessageUpdated → upsertMessage → onCheckpoint`，不引入排队或定时写。`ConversationWriteReason` 区分用户、工具步、终态、恢复。写锁内仍取最新会话、补配置和模型快照、同步提交；节点 ID、选中分支、消息身份和持久字段不符即拦截。事务已成功则先确认基线，再核对写入期间的分支变化。自动上下文准备及一次性保留消费使用同样的延后维护时机，用户显式操作和终态仍补维护。没有变更 `outcomeUnknown`、工具审批或请求协议。
- `commitConversation` 返回本次写入/删除的节点 ID，节点有变更才在同一事务登记 `message_fts_pending`。只存会话 ID，主键合并重复工作，父行删除级联；Room `AutoMigration(36,37)` + `37.json`，保留历史 1–36，旧表与消息格式不变。正式迁移取代开发中临时的 `onOpen` 建表方案，应用和备份暂存继续共用工厂。
- 终态、编辑、导入、恢复、打开和两类消息搜索可补索引，不依赖尾消息是否 `COMPLETED`。补偿在事务内复查待办并读取当前磁盘全部节点，差量更新 FTS/rowid 与清标记同成败。缺页、坏行或索引失败不确认，取消继续抛出；修复前两种搜索均隐藏该会话的旧命中，可能暂时少结果。手动重建清索引与登记全量待办同事务。未给旧版本已存在的索引缺失推断待办，必要时手动重建。
- 红测：`./tools/fast-check.sh app --tests '*ConversationCheckpointPersistenceTest'` 旧回调 7 项失败 6；扩展 10 项失败 3（未初始化、未入库预置内容、重复身份）。临时 SQLite 初版复现旧正文命中 1、打断重建后待办 0。修正后定向 138/138，Android 测试源码编译通过。五次内容变化加终态：6 次同步主写，维护钩子从 6 次减为 1 次（JVM，非 Android FTS 实测）；普通连续用户保存仍即时处理。
- 独立验证：Python 临时 SQLite WAL 使用 36 原建表、KSP 生成的 36→37 SQL、生产 FTS 标记与查询条件，FTS5 使用内置 `unicode61` 而非 Android `simple`。验证旧内容/映射保留、登记失败主写回滚、5 步合并、重开及索引确认失败回滚、过期命中隔离、按最新值幂等修复、模型排除、重建中断续作、双连接删除互斥、外键及完整性。合成数据与 SQL 对照不等于完整 Kotlin/Room 链路或真实进程强杀。
- 追加红测：`onDurableStep` 可能为一次性上下文再次写库。提取回调后 11 项中 1 项失败（`assertFalse(continued)`，外层状态 0 不代表 Gradle 成功）。回调留在写锁外，避免重入死锁；返回后再查取消、会话代次及目标。补测快照补全与终态派生失败重试。
- 最终 `./tools/fast-check.sh app --tests '*Conversation*' --tests '*SessionContext*' --tests '*MessageFts*' --tests '*ContextHistory*'` 实际命中 16 类 141/141，`:app:compileGithubDebugAndroidTestKotlin` 编译成功。无筛选 `./tools/fast-check.sh pre-push` 成功，App 实跑 307、AI `UP-TO-DATE` 339，合计 646，失败/错误/跳过均为 0；新增 13 项逐名命中两轮。ARM64 本地默认不含 workspace。主线 `3fadf0d5` → [Run 51006074582](https://github.com/sakihado/rikkahub/actions/runs/51006074582)（`verify`）成功，`Unit Tests` 通过，`Build APKs (arm64)` 按模式跳过。
- `python3 -m unittest discover -s tools/tests -p 'test_fast_check.py'` 27/27。另核对历史 1–36 均是 Git 原件，1–37 合成引用列只读对照一致；临时 SQLite 副本注入 36→37 事务失败后回滚，重试保持选中位置，原件未变。另用生产 `VACUUM main INTO` 语句对临时 37 版库的已提交 WAL 拍快照，单文件只读重开后最新消息和标记均在，外键与完整性检查通过。不是 Android ZIP/驱动实测。
- 审查补丁 `6b0c0d29`（基线 `69586c3e`）：修复 01B.2a 三项边界——① `ConversationNodeReads` 在成功读页后仅跳过单条损坏节点（坏 UUID、非法 JSON、越界 `selectIndex`）且按读取行数推进分页游标，允许健康节点与分支正常建索引、清理该坏行旧 FTS 词项并确认 `message_fts_pending`（`rebuildAllIndexes` 不再被单条历史坏节点永久卡死，磁盘坏行仍原样保留），而真正读页异常或取消仍中止对账并保留待办与过期命中屏蔽；② `getConversationById` 恢复为纯被动读取，不在工具步中途抽干 checkpoint 待办或触发双倍整会话读库；③ `maintainCommittedConversation` 解耦索引修复与同会话移除附件核查，改经 `pruneAttachments` 独立校验 `upload/` 规范路径、全库 `hasFileReference`、已加载会话全部分支、队列、`submittingMessage` 与草稿，任一子项失败仍保持可重试（取消仍立即中止）。
- `6b0c0d29` 验证：`ConversationIndexRecoveryTest` 新增 7 项并纳入 `tools/app-core-tests.txt`，`:app:compileGithubDebugAndroidTestKotlin` 编译通过；无筛选 `./tools/fast-check.sh pre-push` 实跑 App 314、AI 339，合计 653/653，失败/错误/跳过均 0；临时 SQLite WAL 对照验证注入 FTS 失败时过期词项隐藏、重开后坏行保留且健康分支可搜、模型排除继续生效。主线 `6b0c0d29` → [Run 51015284307](https://github.com/sakihado/rikkahub/actions/runs/51015284307)（`verify`）成功，`Unit Tests` 通过，`Build APKs (arm64)` 按模式跳过。
- 未验：`Migration_36_37_Test`、真实 `simple` 分词、Room 关闭重开/错误注入与并发回收仍需隔离环境。当前跨 checkpoint 仅保留起始快照，不保证保留全部跨步中间引用、跨进程附件清理重试或单节点删归档（`ToolOutputStore`）；不能把索引待办当作清理许可。暂勿据此关闭 01B。
- 回退：统一候选**安装前**保留升级前的完整备份并核对来源。迁移失败保留库及 WAL，必要时安全模式导出，先在副本验证恢复。已升 37 不直接退装只识别 36 的包，不清库、不改 `user_version`。回退业务逻辑仍保留 37 迁移和待办读取，先补齐索引及引用核对；必要时全写可信已知节点，保留同步屏障，不重放工具。
- 下一步 01B.2b：从跨步中间附件引用、归档（`ToolOutputStore`）所有权核对与清理失败跨进程重启补偿的红测开始，无法证明孤立即保留。完成后再出统一候选，按 01B.1 交接验收。01C 尚未开始。

### 最新交接

- 01B.2b / `main` 基线 `e580b5e2`，提交线索 `fix(storage): track intermediate references and recover pending archive and attachment cleanups [apk]`。与 01B.1、01B.2a 合并为 01B 统一运行时验收候选；未新增或修改 Room Schema（保持 37，`1.json`–`37.json` 原样保留），Phase 01 仍施工中。
- 红测：WSL2 x86_64 `./tools/fast-check.sh app --tests '*ConversationReferenceCleanupTest'` 4 项基线用例 4/4 失败，分别复现新建会话跨 checkpoint 中间附件/归档丢失、同节点删单分支未清理专属 `ToolOutputStore` 归档、`COMPLETED` 提交后崩溃在无 `message_fts_pending` 时跨进程清理缺失及不确定所有权保护缺口。
- 跨步引用与归档清理：`diffRemovedReferences` 跳过未变 `MessageNode`（`O(1)` 引用快跳），按所有分支收集 `localFileUrls` 与 `ToolOutputArchiveMetadata.archiveId`；`ConversationSession` 同时累加内存中间替换（`tryUpdate`）与每次提交（`checkpoint` / `flush`）的移除引用，仅追加步骤不写清理日志，checkpoint 期不跑 FTS 或文件/归档 GC，终态或普通 `flush` 统一按最新快照剔除仍存活引用后对账。
- 独立跨进程待办与所有权保护：`PendingReferenceCleanupStore` 在 `noBackupFilesDir/conversation-cleanup/pending.json` 以同目录临时写、`fd.sync`、原子移动持久化待核查 `upload/` URL、会话归档 ID 及整会话删归档标记，与 `message_fts_pending` 完全解耦（索引待办绝不当作删除许可，日志损坏隔离为 `.corrupt` 且不猜删）。提交前登记并持内存提交门栓，并发对账跳过在途事务并按单调修订号确认，主事务回滚后崩溃重启亦因数据库仍持有引用而零误删。
- 无法证明孤立即保留：附件删除前限定 `filesDir/upload/` 规范非符号链接文件，依次核对 `Settings`（用户/助手头像、背景、预设消息、字体路径）、全库 `MessageNodeDAO.hasFileReference` 及挂起后重读的活跃会话全部分支、收件箱队列、`submittingMessage`、`ChatDraftManager` 草稿与在途 `forkConversationAtMessage` 引用栓；归档删除限定 `conversation_tool_archives/{conversationId}/{archiveId}.txt`，核对单会话 `MessageNodeDAO.hasArchiveReference`（覆盖未选分支及 `readConversationNodes` 跳过的损坏原始行）、会话内存与在途分叉栓。任一查询抛错或 `FilesManager.deleteUploadedFile` / `ToolOutputStore.deleteArchives` 磁盘删除返回 `false` 均保留文件并留待重试；整会话删后若同 ID 重建或存在跳过坏行，绝不盲删整个归档目录；分叉插入失败自动回滚已复制的副本归档与新附件。`loadConversation` 打开已 `COMPLETED` 会话以及冷启动检测到 `pending.json` 时均幂等补齐待办。
- 定向与独立验证：`./tools/fast-check.sh app --tests '*Conversation*' --tests '*ToolOutputStoreTest'` 实跑 161/161（首轮 160/161，修正 `withContext(Dispatchers.IO)` 栈恢复复制 `CancellationException` 的引用断言后全绿）；`./tools/fast-check.sh :app:compileGithubDebugAndroidTestKotlin` 零新增告警编译通过（含 `ConversationRepositoryTransactionTest` 新增分支归档检索与分叉失败清理用例）。独立 Python SQLite 37 WAL 对照验证 `EXPLAIN QUERY PLAN` 命中 `index_message_node_conversation_id_node_index`，核实同节点删分支、分叉独立副本、损坏跳过行引用保护、会话级联删除、`foreign_key_check` 与 `integrity_check` 全部通过；`python3 -m unittest discover -s tools/tests -p 'test_fast_check.py'` 27/27。
- 集成门禁与候选交付：无筛选 `./tools/fast-check.sh pre-push`（WSL2 x86_64 含 workspace）通过，App 实跑 323（`ConversationReferenceCleanupTest` 8 项、`ToolOutputStoreTest` 5 项均在 `tools/app-core-tests.txt` 默认门禁逐名核实）、AI 339、Workspace 65，JUnit 合计 727/727，失败/错误/跳过均 0，`git diff --check` 通过。候选构建与 CI 产物见本提交对应 Actions `release` Run（待构建完成后补记精确 SHA、Run ID 与未签名 APK 摘要）。
- 未验与回退：Android 真机 Room 36→37 迁移、实机 `simple` 分词与实机文件/归档操作尚未执行。**装机前必须先完整备份升级前数据并核对来源**；回退同 01B.2a（已升 37 不退装仅识 36 的旧包，保留 37 迁移、索引待办与引用核对后再回退业务逻辑，不确定文件一律保留，不重放工具）。
- 下一步（01B 统一候选真机验收）：维护者备份并安装本批候选包后，按 `docs/refactoring/acceptance.md` 执行 `E2E-MSG-001` → `E2E-DATA-001` 与 `E2E-ARC-001`（分叉后回读与归档独立性），结合 L4 正常升级与文件/搜索观察完成 01B 验收；通过后再启动 01C（Web 出口最小化）。
