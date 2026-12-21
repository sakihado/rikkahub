# Phase 08 · 凭据隔离、Backup v2 与历史功能清理

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 基础：[01](phase-01-safety-persistence.md) · 按范围复核：[03](phase-03-tool-workspace-runtime.md)、[05](phase-05-prompt-compiler.md)、[07](phase-07-coordinator-web.md)

**当前批次：待决策 · 各专项分别确认。** 08A 凭据、08B 备份、08C 功能/数据、08D 资源/构建是不同发布单元。不能把密钥迁移、备份换代、Room 删除与大批资源清理塞进同一次切换。未获授权的项目保持现状；不要为“完成九阶段”主动删功能。

## 1. 进入条件与源码入口

01 的原件保护、只读恢复与 Web 最小字段必须有效。每个专项先交代：旧格式、目标格式、可用脱敏样本、读写切换点、中断恢复、不可逆点、最低兼容版本、维护者批准范围。不碰用户真实备份或线上服务做破坏性试验。

- `ai/src/main/java/me/rerere/ai/provider/`：`AccountCredentialProvider.kt`、`ProviderSetting.kt`、`ProviderManager.kt`、`providers/`。App 包根 `app/src/main/java/me/rerere/rikkahub/`：`data/ai/account/`、`data/ai/mcp/`、`data/datastore/{PreferencesStore,Settings,SettingsFields,SettingsNormalization}.kt`、`migration/SettingsJsonMigrator.kt`、`web/routes/EventsRoutes.kt`。
- `data/sync/{BackupManager,DatabaseBackup,PendingRestore}.kt`、`data/sync/s3/`、`ui/pages/backup/`、`RikkaHubApp.kt`；核对本地、WebDAV、S3 的归档生成与启动前恢复。检查 `FileFolders`、媒体文件、附件和归档的实际纳入范围，不假定所有工作区或设备密钥都可跨设备导出。
- `data/db/{AppDatabase,AppDatabaseFactory}.kt`、`data/db/entity/GenMediaEntity.kt`、`data/db/dao/GenMediaDAO.kt`、`data/repository/GenMediaRepository.kt`、`app/schemas/me.rerere.rikkahub.data.db.AppDatabase/`。查全部备份、导航、DI、资源、清单、测试和 Web 消费者。

## 2. 08A · 凭据隔离

**SHOULD**：先演化 `:ai` 已有账户凭据接口或增加窄 `ProviderCredentialResolver`，由 App 适配原 `SettingsStore`，不让新请求路径依赖整份 `Settings`。再逐类迁入 `CredentialVaultStore`。非敏感配置继续单文档，按字段切片和 `distinctUntilChanged` 订阅，不强拆四个配置文件。OAuth 续期只写对应秘密状态，不广播整个设置对象。

### 盘点清单（MUST，按真实字段补齐）

| 范围 | 核对内容 |
| --- | --- |
| `providers` | API Key、账户 OAuth 访问/刷新令牌、Vertex 服务账户私钥、配额和模型自定义鉴权头 |
| `searchServices`、`mcpServers` | 服务密钥、鉴权头、OAuth、URL 或环境变量中的敏感值；包括其他独立存储 |
| `ttsProviders`、`asrProviders`、`mediaGenerationProviders` | 供应商密钥、令牌与鉴权参数 |
| `webDavConfig`、`s3Config`、`uploadS3Config` | 口令、访问密钥和临时凭据；备份桶与临时上传桶分开 |
| 网络与 Web | `networkSetting.proxyPassword`、`webServerAccessPassword`、其他嵌入式鉴权信息 |
| 非 Settings 来源 | 盘点 SSH、跳板机、设备绑定材料、历史设置快照和崩溃日志；保留已有独立保护，不把不可导出值强行回填为明文 |

**迁移顺序**：为每个实体确定稳定 UUID/作用域与秘密引用 → 校验原件可恢复 → 幂等写 Vault → 验证可读 → 发布已脱敏设置与迁移状态 → 确认重启、续期、备份与恢复可用后，才清退旧副本。凭据与配置不能靠两次无关联写入假装原子；中断可继续或回到一致旧状态。并发 token 刷新不得被旧快照覆盖。空值、显式清除和不可读取区分处理；Vault 不可用时禁止默认值覆盖或降级输出明文。

**切换前的硬条件**：08B 尚未能处理新秘密来源时，必须保留可验证的兼容备份/恢复路径，或停在适配层不启用破坏性迁移。不能发布一个看似成功却丢密钥的旧版备份器。秘密只在需要的调用点解析；浏览器只看到必要状态。用哨兵扫描 SSE、REST、错误、日志和非敏感备份文件；测量续期前后设置流发射和无关 UI 重组，不只检查功能可用。

## 3. 08B · 备份先双读，后切写

**MUST**：保留 `backup_*.zip` v1 恢复，先建立只读识别与离线恢复夹具。v2 目标包含 `manifest.json`（版本、范围、条目与验证信息）、脱敏 `settings.json`、按明确导出策略处理的 `credentials.json` 以及用户选择的数据库/附件。**单独放一个明文 JSON 不等于保护了凭据**；在明确保护方式、跨设备恢复和用户授权前不默认导出秘密，未包含或不可迁移的凭据必须如实提示，不伪称可完整恢复。

1. 识别 v1/v2 与范围，拒绝未知或损坏格式。旧版 `settings.json` 通过兼容迁移解析，按稳定 ID 提取密钥，保留助手、模型、会话、节点与配置引用。多次恢复不重复创建实体。只恢复设置时不能清空现有聊天或未选择的秘密。
2. 复用 `PendingRestore` 暂存、发布与启动时应用流程；先校验解包边界、冲突/重复条目、大小、所选内容完整性、数据库与 WAL 配对，再处理设置、Vault、数据库与附件的一致切换。部分失败不得混用新旧代次；失败可再次启动或显式恢复原件。
3. 分别对本地、WebDAV 和 S3 验证同一格式；测试设置单独恢复、完整恢复、并发刷新、旧字段、异常断电、重复应用、缺附件、错误凭据与迁移后重新导出。保留 `launchCount` 兼容，核对原始附件 URI、分支、签名、上下文、收藏、工具归档和媒体引用。缺失资源明确告知，不捏造数据。

回退：写端与读端分离开关，保留 v1 读路径与已导出 v2 的读取能力。若旧客户端已无法读取新配置，使用已验证的恢复版本和配套快照，不能仅 `git revert` 后让旧应用直接打开新数据。

## 4. 08C · 功能和数据按依赖清理

以下每一行都是独立候选，先 `git grep` 查全局引用、再确认替代/迁移/告知方案，最后删除。不能把“当前不用”当作“旧用户从未存过”。

| 候选 | 前置与不可破坏项 |
| --- | --- |
| 旧 RP 页面、字段与依赖 | 05 已断执行并保护系统变量。检查 `lorebookIds`、`modeInjectionIds`、`messageTemplate`、`regexes`、旧备份与 Web 表单；删除 UI 不等于可删历史解析能力。 |
| 旧 `imggen` / `GenMediaEntity` | 区分仍在用的 `media_creation` 与历史媒体；先确认旧数据保留、迁出或明确删除策略。独立做 Room 升级，不能顺手删其他表。 |
| 第三方导入器 | `Chatbox`、`CherryStudio`、`DeepSeek` 仅在批准后移除入口与无用实现。区分第三方导入和旧设置/备份迁移，不删共享解析器。 |
| `JavascriptTool` / `ScreenTimeTool` / `CalendarTool` | 01 的逐项解码与 03 的注册兼容已验。确认移除功能、权限、Manifest、UI 与调用点；保留历史消息只读展示。验证 Workspace/HostShell 实际能否覆盖用户需求。 |
| 推广内容 | 分别核查 `RecommendedProviders`、`Sponsor`、`Leaderboard` 与资源引用；不能删除用户已保存的 Provider 或改变稳定 ID。 |

**Room MUST**：编制基线 v36。若届时仍为 36，升级 36→37；否则从实际当前版递增。自动删除用对应 `@DeleteTable` / `@DeleteColumn` 与 `AutoMigrationSpec`；涉及迁出数据时先完成明确迁移。提交新 Schema JSON，保留全部历史，测试旧版到最新版、迁移后读取/搜索/分叉、备份恢复和空库首次启动。先在副本验证可恢复，再批准不可逆删除；真实 SQLite/Room 验证不能由 Kotlin 编译替代。

## 5. 08D · 资源与构建清理

- `:ai` 的 Compose 插件和 `ProviderSetting` 的 `@Composable` 描述迁到展示层，保留序列化和模型配置语义。确认没有消费者后再移除依赖。
- 仅评估 `app/build.gradle.kts` 的直接 `libs.quickjs`，保留 `:common` 的 `QuickJSFetch.kt`、`:search` 的 `CustomJsSearchService.kt`、版本目录及必要测试替换。在移除任何 JVM substitute 前后实际跑相应测试。
- 编制基线 `app`、`oauth`、`search`、`ui` 各 9 个 `values*/strings.xml`；按只留 `values`、`values-zh` 的原提案，共 28 个其他变体文件，**不是 28 种语言**。重新盘点并明确繁体等变体是否保留，先获批准。保留 `values-night` 等非语言限定资源，更新 `tools/i18n/config.yml`、`localeFilters` 和相关清单，验证回退与资源链接。
- 最后才解除根 `build.gradle.kts` 的 `ratchetFrom("origin/master")` 耦合，清理已过时的 `[FORK-MERGE-POLICY]` 注释，保留其中仍有效的行为说明，更新 `AGENTS.md`。不得夹带全仓格式化或擅改 CI 发布策略。

## 6. 验收与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **按获准的专项选择**：08A 切换后在合成账户或获准测试账户跑 [E2E-RUN-001](acceptance.md#e2e-run-001)；08B 或 08C 涉及数据迁移时用 [E2E-DATA-001](acceptance.md#e2e-data-001) 做前后对照，涉及历史归档再加 [E2E-ARC-001](acceptance.md#e2e-arc-001)。只恢复设置的样本应验证聊天未被覆盖，不假定备份含聊天。
- 08C 改工具入口时加 [E2E-TOOL-001](acceptance.md#e2e-tool-001)，使用仍受支持的工具。08D 纯构建/资源清理以资源链接和真机界面为准。禁止把秘密、恢复文件或原始用户对话交给调试模型；Vault、Room 和备份完整性必须用独立样本验证。

### 独立检查与收口

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*Settings*Test' --tests '*ProviderAccountManagerTest'
./tools/fast-check.sh resources
./tools/fast-check.sh pre-push --with-web
```

按选中专项补跑实际迁移、备份、脱敏、Room 测试及受影响的 `:common`、`:search`、`:speech`、`:oauth`、`:ui` 等模块任务。核实真实可用任务名和执行结果。CI 复核 Android 打包；用授权测试设备和合成凭据验证升级、恢复与资源，不使用真实用户库试删。

- [ ] 每个已启动专项有独立提交、测试证据、旧读兼容和可执行的数据恢复路径。未实施项标明保留原因，不能一起标为完成。
- [ ] 08A/08B 切换顺序经中断注入验证；无 UUID 漂移、无重复秘密、无凭据泄漏。08C/08D 有批准范围与逐项引用审查。
- [ ] 对照总纲记录已交付能力、剩余兼容层、未验证范围和暂缓项；只在必验条件满足后关闭相应专项。

### 最新交接

- 最近完成 / 提交：无；没有执行凭据、备份、数据库或资源迁移。
- 待决策：专项批准范围、秘密导出与跨设备策略、删表前历史数据处置、保留语言变体。
- 下一步：先盘点真实字段和可恢复样本；未经确认不切换写端、不删文件或用户数据。
