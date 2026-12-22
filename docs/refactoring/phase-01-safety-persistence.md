# Phase 01 · 配置安全、增量持久化、Web 脱敏与叶节点清场

[返回总纲](../architecture-refactoring-plan.md) · 前置：[00 基线](phase-00-baseline.md) · 下游：[02 双速会话与服务拆解](phase-02-turn-engine.md)

**当前批次：节点 1 候选构建与真机调试验收。** 01A 与 01B 已封板，01C、01D 代码及本地门禁完成；真机验收前不切换阶段。

## 1. 已封板基线（01A & 01B · 只读契约，禁止扩写）

- **01A 配置安全（`24df09bd`）**：DataStore 初始化与迁移前先向 `noBackupFilesDir/settings-snapshots/` 写入原始字节快照；整体解析失败进 `SafeModeActivity` 只读恢复页（不静默覆盖原件、不 `halt(1)`）；`Assistant.localTools` 通过 `LenientLocalToolOptionListSerializer` 逐项容错忽略未知 `type`；Provider / Assistant / Search / MCP 四类列表支持单项损坏隔离与历史会话绑定核验。
- **01B 脏节点持久化（`e7f50f4b`）**：`planNodeWrites` 按节点 ID、位置、`selectIndex` 与消息值增量写入 `MessageNodeEntity`（主事务确认后推进 `lastWritten`）；工具步 `onCheckpoint` 跳过 FTS 扫描并通过 Room v37 `message_fts_pending` 与 `ConversationReferenceCleanup` 在终态/重启补偿索引与孤立文件清理。**按总纲工程尺度，此实现即为存储与清理复杂度上限，后续严禁再扩写引用 GC 或新增恢复表。**

## 2. 01C · Web 设置出口最小白名单脱敏（MUST）

**源码入口**：`app/src/main/java/me/rerere/rikkahub/web/` 下 `WebApiModule.kt`、`routes/{EventsRoutes,SettingsRoutes,ConversationRoutes}.kt`、`dto/WebDto.kt`、`data/datastore/Settings.kt`、`:ai` 的 `ProviderSetting.kt` → `web-ui/app/{services/events.ts,stores/hooks/use-settings-subscription.ts,types/settings.ts}` 及实际前端消费者。

- **最小白名单 DTO**：替换 `EventsRoutes.kt` 中 `/api/events` 直接序列化完整 `Settings` 的实现。按 `web-ui` 实际展示与交互所需建立白名单设置 DTO，仅输出助手摘要、可用模型显示信息及搜索/MCP 开关状态。
- **零凭据出境**：所有 Provider API Key、账户 OAuth 访问/刷新令牌、Vertex 服务账户私钥、自定义鉴权头、搜索/MCP/TTS/ASR/媒体生成密钥、WebDAV/S3/上传桶凭据、`proxyPassword` 与 `webServerAccessPassword` 一律禁止序列化出境（前端若需感知配置状态，仅允许输出布尔型 `configured`）。若保留任何 Web 设置写入口，严禁把脱敏结构回写覆盖真实凭据。

## 3. 01D · 零耦合叶节点死代码、废弃表与多语言清场（MUST）

在进入核心架构拆解前一次性清掉零核心耦合的历史死包袱（建议按以下 3 个独立可回退小批次提交）：

1. **移除三方导入器与推广模块**：
   - 删除 `data/sync/importer/{ChatboxImporter,CherryStudioProviderImporter,DeepSeekImporter,DeepSeekMigrator}.kt` 及对应单测、`BackupVM` 与备份页中的三方导入入口（保留原生备份恢复与 `AssistantImporter`）。
   - 删除无引用的 `data/model/Leaderboard.kt` 以及 `Sponsor.kt`、`SponsorAPI.kt`、`SettingDonatePage.kt`，同步清理 `RouteActivity` 与 `DataSourceModule` 对应注册。
2. **移除已废弃 `imggen` 模块并删表（Room 37 → 38）**：
   - 删除 `ui/pages/imggen/{ImgGenPage,ImgGenVM}.kt`、`GenMediaRepository`、`GenMediaDAO`、`GenMediaEntity` 及 `RouteActivity`、`RepositoryModule`、`ViewModelModule` 绑定（新 `media_creation` 模块保持不变）。
   - `AppDatabase` 递增至 `version = 38`，使用 `@DeleteTable(tableName = "GenMediaEntity")` `AutoMigrationSpec` 自动删表，提交 `app/schemas/me.rerere.rikkahub.data.db.AppDatabase/38.json`（保留 `1.json`..`37.json`）及真实 SQLite `Migration_37_38_Test`。
3. **移除 3 个旧本地工具、收敛中英双语并同步文档**：
   - 删除 `JavascriptTool`、`ScreenTimeTool`、`CalendarTool`、`GetScreenTimeToolUI`、`JavascriptToolTest` 及 `LocalToolOption`、`LocalTools`、`AssistantLocalToolPage` 对应分支与多余权限提示（旧配置残留的 `"javascript_engine"` / `"screen_time"` / `"calendar"` 由 01A 逐项容错自动忽略；移除 `app/build.gradle.kts` 直接 `libs.quickjs` 依赖，保留 `:common` 与 `:search` 的 QuickJS）。
   - 删除 `app`、`ui`、`search`、`oauth` 四个模块下的 `values-{ar,de,ja,ko-rKR,ru,th,zh-rTW}` 共 28 个语言目录（仅保留 `values`、`values-zh` 及 `values-night`、`values-v30` 等非语言限定目录），同步将 `tools/i18n/config.yml` 与 `app/build.gradle.kts` 的 `localeFilters` 收敛为中英双语（`web-ui` 本身已仅含 `en-US` / `zh-CN`）。
   - 精简 `AGENTS.md` 中过时的上游合并教条与旧 Transformer 清单，并将 `app/src/test/resources/acp-v1/README.md` 末尾引用路径更新为 `docs/refactoring/phase-06-acp-backend.md`。

## 4. 刚性验收门禁

- **结构与静态门禁**：
  - [x] `rg "ChatboxImporter|CherryStudioProviderImporter|DeepSeekImporter|ImgGenVM|GenMediaEntity|SponsorAPI|Leaderboard|JavascriptTool|ScreenTimeTool|CalendarTool" app/src/main/` 仅允许 `app/src/main/java/me/rerere/rikkahub/data/db/migrations/Migration_37_38.kt` 中一行精确匹配 `@DeleteTable(tableName = "GenMediaEntity")`，其余命中数为 `0`。
  - [x] `fd -t d "values-(ar|de|ja|ko|ru|th|zh-rTW)" app ui search oauth` 命中数为 `0`，且 `app/schemas/.../38.json` 已纳入版本控制。
- **定量单测与本地集成门禁**：
  - [x] **01C 伪密钥哨兵测试**：构造填满全类伪密钥的 `Settings` 样本，断言 `/api/events` 首帧/更新及设置相关 REST 响应体中伪密钥子串出现次数 `== 0`。
  - [x] **01D 兼容与迁移测试**：含 `"javascript_engine"` / `"screen_time"` / `"calendar"` 的旧 `Assistant` JSON 反序列化不报错且正常保留其余工具；真实 SQLite `36 → 37 → 38` 迁移测试通过。
  - [x] 执行 `./tools/fast-check.sh resources`、`./tools/fast-check.sh :common:test :search:test`（核验 QuickJS 未受影响）与 `./tools/fast-check.sh pre-push --with-web` 全部通过。
- **节点 1 真机调试验收**（按 [验收手册](acceptance.md) 执行）：
  - [ ] **先完整备份升级前数据**（库升至 v38 后不可直接覆盖退装旧包），打包 `[apk]` 安装验证真实老库升级启动正常；自动调试会话跑通 [E2E-MSG-001](acceptance.md#e2e-msg-001)；真机搜索历史消息与浏览器连接选模型均正常。

### 最新交接

- **当前状态**：01A（`24df09bd`）、01B（`e7f50f4b`）封板，01C、01D 本地完成，节点 1 候选提交走 `[apk]`，以实际 Release Run 与安装来源确认构建身份。
- **真机基线**：维护者确认已装 `e7f50f4b`，核对 Release Run `51038586076` 成功；这是 01B 包，不是节点 1 候选包。
- **`E2E-MSG-001` 独立基线 PASS**：五项调试工具已挂载，仅操作获准的无工作区合成会话，保留既有测试记录。
- **回执**：`send(answer=false) → edit → select(0)` 各一次，均 `execution=completed`、`persisted=true`、`toolCalls=0`，无重发、无代批。
- **回读**：`debug_read(messages)` 节点 4→5，仅新增一个用户节点；同节点 A/B 编辑后选 B、切回后仅 A 选中，原记录保留，未新增助手回复或生成轮次。
- **收尾**：保留新增双分支节点；`phase=idle`、`awaitingApproval=false`，队列为空且 `paused=false`。
- **节点 1 BLOCKED**：上次核实的 01B 包为 Room v37，非验收候选；待候选包就绪，先完整备份再覆盖升级，验证 v38 迁移、历史搜索、Web 选模型与脱敏，并重跑本卡。
- **升级前另存**：已装 `e7f50f4b` 的本地导出须同时勾选「聊天记录」「文件」；ZIP 不含旧图库 `images/`、工作区和会话工具归档。v38 删除旧图库表与入口，所需旧图先保存到系统相册，重要未覆盖数据另备份。
- **01C PASS**：`8765c4b2` 本地 `pre-push --with-web` 与远端 `verify`（Run `51060673407`）通过；SSE 两帧与 9 个设置 POST 响应均未命中 31 种伪标记，写后标记保留。
- **01D.1**：移除三方导入、推广模块及相关入口和注册；保留原生本地/WebDAV/S3 备份恢复、`AssistantImporter`、DeepSeek API 配置及旧设置字段兼容映射。
- **01D.1 PASS**（`97fb8f48`，远端 `verify` Run `51063683573` 成功）：目标导入器和推广入口零引用；`resources`、无筛选 `pre-push` 通过（App 325、AI 339，零跳过、零失败）。
- **01D.2**：移除旧 `imggen` 及入口；Room v38 仅删废弃图库表，保留新版 `media_creation` 和持久文件；1～37 历史 Schema 字节不变。静态门禁仅豁免迁移注解原行。
- **01D.2 PASS**（`416339df`，远端 `verify` Run `51065319522` 成功）：`resources`、无筛选 `pre-push`（App 325 实跑、AI 339 增量复用）通过；`Migration_37_38_Test` 已编译，未运行 Android 仪器测试。
- **迁移证据**：临时 SQLite 3.45.1 文件库实跑 Room 生成 SQL 36→37→38 并重开，结构、消息分支与选中项、FTS 映射与待办、新媒体记录、完整性和外键检查通过；不替代真机升级。
- **01D.3 静态 PASS**：退役 JS、屏幕时间和日历工具及三项专属权限，保留手机操作启动器查询、8 个现有工具选项与 `common`/`search` QuickJS；四模块删除 28 个语言目录，仅保留中英文和非语言限定资源。
- **01D.3 本地 PASS**：`resources`、`:common:test :search:test`、`pre-push --with-web` 通过；App 326、AI 339（增量复用）、common 6、search 20，均零跳过、零失败。旧助手混合工具保序、全退役不授权、备份往返与重启恢复通过，QuickJS 搜索 4/4。
- **下一步**：核对候选 SHA/Run 和升级前备份；维护者覆盖升级、授权独立合成会话后，重新核对调试工具并获准再跑 `E2E-MSG-001`。不得以旧基线或本地测试代替正式验收。
