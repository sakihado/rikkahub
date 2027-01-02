# 检查与交付速查

## 本地何时跑

**本地用尽量少的等待拦住明显错误，常规回归由远端 `verify`（或打包前同一组检查）负责。** 不按 push 次数重复跑。过去本地与 CI 共用包通配符，新增的 19 个离线策略实验在一次 670 秒的检查中就占了 427 秒。现在接受一部分跨模块、长场景问题到 CI 才发现，不用手机再复制一轮 CI。

1. **只改文档**：审 diff、`git diff --check` 和 `git diff --cached --check` 即可。导航表改动另验导航；`src/` 下随包发布的 Markdown 算代码。纯 CI 配置核对实际改动和语法，不必构建 App。
2. **单一、影响明确**：迭代时选最小相关范围，例如修复时跑能复现的用例、改 Web 跑 `web`。最终输入上已有针对性验证，推送前只补缺口，不再另跑 `pre-push`。改工具跑相关工具测试；改 wrapper 或导航跑 `python3 -B -m unittest discover -s tools/tests -p 'test_*.py'`，或用下述自动检查覆盖。
3. **尚未验证或混合改动**：在本批准备交付时跑一次 `./tools/fast-check.sh pre-push`。先用 `--plan` 核对范围也可以。需要检验具体行为就点名测试，不能用编译成功代替。已验证相同树、范围和构建输入可复用；未确认就补测，不把跳过说成通过。
4. **跨模块 API、分叉合并解冲突、重大重构收官或影响不明**：在集成树用 `pre-push --wide`，补实际受影响的调用方与专项。只做无冲突的分支晋升，原目标是源的祖先、结果树相同且工作树干净时可复用。业务验收仍按下文选择。

### 自动检查选什么

`pre-push` 以本地 `origin/main` 和 HEAD 的共同祖先为基线，合并未推送提交的净变化、暂存、未暂存及未忽略的新文件，不联网、不只看最后一笔。基线缺失会停止；可用 `FAST_CHECK_BASE=<已验证提交>` 指定比较起点。提交前确认实际推送内容和检查的工作树一致。空差异只查空白，不代表验证过 HEAD。

| 累计改动（混合取并集，Gradle 最多启动一次） | 自动选择 |
| --- | --- |
| 普通 Markdown / Kotlin 或导航表 | 普通文档只查空白；`.kt` 或导航表变动加导航检查 |
| `tools/`、`.github/` / `web-ui/` | 前两者跑工具回归（含导航，不代替工作流语法核对）；前端跑类型与 SSE 检查 |
| `core/model`、`ai/engine`、`core/runtime`、`ai` 或已知 Android 库源码 | 只跑改动模块单测，含改动的 `workspace`；改公共接口主动加 `--wide` |
| `acp/` 的 `:acp`、`capabilities/` 的 `:tools` 实现 | 本模块 Debug 单测，改生产代码还验 App 短回归和设备测试编译、资产合并 |
| `core/storage` 源码、测试夹具或 `schemas` | Storage 的 Debug 单测、App 短回归、设备测试编译与资产合并；历史 schema 只在 `core/storage/schemas` 维护 |
| App 资源、Manifest / assets | 链接资源 / 合并资产，不跑 App 单测 |
| 仅 App 单测源码或资料 | 编译单测，不猜测要执行哪些类；验证行为直接用 `app --tests` |
| App 正式代码 | Kotlin + [本机短回归](app-smoke-tests.txt)，并编译设备测试、合并测试资产 |
| App AndroidTest、mock、history-v1 夹具 | 编译设备测试、合并测试资产；不启动模拟器 |
| 构建规则、未知路径或 `--wide` | 加导航、Model、Engine、Runtime、Storage、Tools、ACP、AI 单测、App 短回归、资源、设备测试编译和资产；桌面加 workspace，ARM64 可用 `FAST_CHECK_INCLUDE_WORKSPACE=1` 补上 |

设备组共用测试 APK，正式 API 变动也可能破坏编译，常规 `verify` 不验它。动到共享接口、夹具或打包规则时要覆盖这个缺口，必要时另验合并产物、派对应设备组。路径选择不能推断所有调用方，也不保证能验到原生、Release 或设备行为。

### 手动范围

```bash
./tools/fast-check.sh app                         # 默认：App 编译和短回归
./tools/fast-check.sh app --tests '*ReadingScopeTest'  # 替换短回归，按需点名类或方法
./tools/fast-check.sh ai                          # Model / Engine / Runtime / AI；--tests 只过滤 AI
./tools/fast-check.sh :core:runtime:test --rerun  # 强制单跑会话内核，核对 Runtime XML 与无 App 任务
./tools/fast-check.sh :acp:testDebugUnitTest      # 协议镜像；管线、SQLite、工作区组合仍在 App
./tools/fast-check.sh :core:storage:testDebugUnitTest # Room 迁移、FTS 和损坏回调
./tools/fast-check.sh :ai:engine:test --tests '*AgentLoopTest'
./tools/fast-check.sh :ui:testDebugUnitTest --tests '*DataTableLayoutTest'
./tools/fast-check.sh resources                   # App 资源链接
./tools/fast-check.sh web                         # 前端类型与 SSE，不运行 Gradle
./tools/fast-check.sh pre-push --plan             # 看本批选项；--with-web 可强制加 Web
./tools/fast-check.sh pre-push --wide             # 扩大本地范围，不等于完整 CI
./tools/fast-check.sh context-eval                # 生产对照和四个离线策略实验类，不调用在线模型
```

- 本机短回归只列便宜、稳定的完整类名，避免包通配符把新实验自动带进来。新回归先确认纳入[远端 App 核心组](app-core-tests.txt)或相应模块。策略改动、评测专项按需跑 `context-eval`；需要可核对的 C07.1C 报告时仍用[专项流程](../docs/references/context-strategy-evaluation.md)，不把普通测试当成报告。
- `--tests` 在 `pre-push` 中显式请求 App 定向测试，替换默认短回归；不会过滤其他模块。`--plan` 和 dry run 不算验证。查看 `--help` 和 `git rev-parse --git-path fast-check-logs`。保留 `--no-daemon`、缓存和内存限制，跨工作树串行；不例行 clean、全仓格式化或本地 Release/AAB/R8，不撤远端宿主或设备检查。

## CI 和装机

**推送前由施工 Agent 判断交付目的。** 用户明确要求优先；否则看本次目标、上次实际交付以来的累计变化，以及现在装机能获得什么收益或验证什么。不要只看最后一笔提交、改动量或是否到达批次终点。最后只补了测试，也可能正好完成了值得试用的功能。

| 目的 | 何时选 | 末次提交与后续动作 |
| --- | --- | --- |
| 仅验证 | 内部重构、中间批次、仅工具或测试等，尚无独立装机价值 | `[verify]`（兼容 `[no-apk]`），不挂下载监听 |
| 打包验证 | 需要确认 Release 能构建，例如大规模模块迁移后，但无需装机 | `[apk]`，核对远程构建结论，不下载、不导出 |
| 装机交付 | 用户要包、约定实机验收、修复用户正在遇到的问题，或已有可直接体验的收益 | `[apk]`，主动后台下载，完成后申请导出 |

[工作流](../.github/workflows/build-fileapi-debug.yml)按 `main` 推送的路径过滤，命中忽略规则的纯文档不触发。对会触发的推送，在末次提交显式选一个标记；无标记仍默认 Release，只作兜底。测试通过后才打 ARM64 Release 包，需要同时构建 Debug 时改标 `[both]`。手动运行以指定模式为准，`compose` 含模拟器验证，不产出交付包。构建模式不能代替交付目的：有 APK 不等于要导出。

### 业务验收选择

- **普通批次**：按上文完成本批必要检查，按本批可能破坏的行为选下表对应组，可不派、单选或组合。普通设置、独立 UI 或纯算法调整优先常规 CI 和针对性回归；改设备测试框架要验证受影响的组。先按候选 SHA 和组别查已有运行；匹配的报告核对后复用，仍在跑的记下运行 ID，待结果出来再核对，不重复派发。
- **重大里程碑**：涉及会话执行与历史存储的跨组件重构收官，在同一最终候选 SHA 上核对常规 CI 和 `room`、`smoke`、`originals` 三组结果，另补专项指定场景。中间提交可以待验；指定场景失败、跳过、缺报告都不能算通过。全套不含 `live`，也不是每次 push 或 APK 发布的门槛。
- **例如 H05**：调旧库迁移样本时先验 `room`；正式替换会话执行和存储路径、准备收官时才必须在同一候选上验三组。设备测试只覆盖列出的场景，不能替代常规 CI；常规 CI 也不证明设备升级成功。
- **结果分开报**：Actions 中 `verify` 是常规验证，`release` / `both` 含打包，`E2E / …` 是设备验收。失败先看实际停止的步骤，区分构建、业务回归、测试代码或夹具、基础设施；证据不足写待定位。相同 SHA 的同一前置错误合并说明，不把没执行的场景报成业务失败，也不靠自动重试消除失败。

行为保持型重构先在原实现固定同一场景的基线（请求、实际派发、存储、重开），验收时说明有意变化；不因改了类名就重写预期。

| 要证明什么 | 优先用什么 | 不能替代什么 |
|---|---|---|
| 算法、状态、授权、实际派发次数和失败分支 | 模块测试；跨组件用真实业务入口配可控模型、工具和故障点 | 点击页面不能证明恰好一次派发 |
| Android 上历史原件重读、事务、回滚、索引 | `./tools/e2e.sh room`，隔离运行 `OriginalHistoryRoomTest`、`ConversationRepositoryTransactionTest`、`DatabaseBackupTest`、`BackupManagerTest` 和 `HistoryUpgradeTest`，按冻结 Room 41 与备份副本核对转换、失效上下文坐标、迁入编辑与重答、分叉和 v2 待审批备份重开 | 不代表日用库已切换 |
| 聊天、排队、停止、编辑、恢复、冷启动、断流与 502 | `./tools/e2e.sh smoke`，完整 Debug App 和本机模拟模型 | 不证明[隔离 v2 已走生成链](../docs/message-history-design.md#h04-从实际消费者撤下聚合回复的写入职责)，也不证明真实模型响应 |
| 隔离 v2 页面、生成、补充与强停重开 | `./tools/e2e.sh originals`，正式数据库装配，复用下述聊天脚本 | 不含 v1 导入、真实供应商或日用库切换 |
| 聊天列表布局及组件交互 | Actions 的 `compose` 模式 | 不证明完整会话行为 |
| 真实流式回复和用量 | 独立授权的 `live`，见下文 | 不替代确定性的回归 |

`room`、`smoke`、`originals` 的工具预检只跑 `test_e2e.py`，仍安装依赖并随 App 构建内嵌 Web。完整工具回归与 Web 类型/SSE 检查由常规 CI 负责；设备组成功不能抵消常规 CI 失败。

设备组在已推送且干净的分支手动触发，依赖已登录的 `gh`、`jq`、Python 3。`room`、`smoke`、`originals`、`live` 不运行常规 Gradle 单测或发布任务，不代替常规 CI。长任务放后台。复核基线、候选版本、实际用例和未验项；测试环境故障与业务失败分开处理。`room` 按类名和方法核对实际 XML，缺项、跳过、重复、失败均不通过，报告见 `build/e2e/room-<运行 ID>-*/`。

**取回报告不重跑。** `./tools/e2e.sh collect <运行 ID> [完整 SHA]` 默认核对 HEAD；工作树已推进时指定原提交，不取「最近一次」。按受测提交的校验脚本版本选择本地兼容规则，不能凭缺少文件或阶段降级。旧版四请求只按当时记录的用户输入或交错历史验收，不证明断流、502 或错误卡检查通过。未知版本保留报告，改用匹配的可信工作树复核；不要因此重新派发，尤其是 `live`。更新报告契约时同步核对 `tools/e2e.sh` 与工具回归。

### 云端聊天 E2E

- **为什么提前做**：在内核重构中，以用户实际操作和真实出站请求约束行为，不把测试绑在某版会话内部结构上。`ChatSmokeTest` 启动完整 GitHub Debug，在一次性模拟器中通过 UI Automator 操作；首阶段写入合成会话与模型配置，故障阶段按场景切换网络重试，复用 `app/src/mock` 下的本机模型服务，不读账号或模型密钥。不要把 `tools/e2e/run-smoke.sh` 指向开发设备。仅在一次性模拟器的模拟聊天中，若读取界面超时且被系统 Pixel Launcher 无响应弹窗遮挡，保留 `launcher` 截图和界面树，关闭该桌面进程后只重复一次界面查询。不能重放输入、跳过阶段或处理应用自身无响应。
- **聊天与停止**（`chat → restart`）：第一轮完成，第二轮收到片段后由服务器保持连接。连续排两条，点停止后要同时观察到服务端断连和队列暂停；改第一条再恢复。核对四次出站的问答顺序，停止时的正文仍在，旧稿未发，新稿只开一轮。全部发完后强停再启动，查原会话、Room 顺序与 `CANCELLED`；强停前另写入一条已确认的普通输入，冷启核对原身份和暂停，手动恢复仅入史一次，再删除样本，无额外出站。
- **断流和拒绝**（`disconnect → gateway → reopen`）：关闭网络重试，首段正文可见后由模拟端重置连接，核对网络错误、未完成原文与 `ERROR`。再冷启动，开启重试，下一请求仍有前面的正文。模拟端返回 HTTP 502、服务码 `context_length_exceeded`，应显示服务端错误，不缩减重发、不生成虚假回复。再重开核对历史不重放。五阶段共六次请求；正常阶段的意外错误卡不通过，「未完成输出」本身不是错误卡。
- **隔离 v2（originals）**：在另一台一次性模拟器上用 `OriginalHistoryRunner` 选择七阶段脚本，Room 与仓库走正式装配，保留同一测试库、会话和候选。先跑相同五阶段，检查实际采纳响应、未完成正文、失败尝试与重开后的身份。再经 `supplement → verify` 在流式中补充、普通排队，放行 `get_time_info`，核对工具结果后才带补充，普通队列另开一轮；再次强停重开，先确认没有自动请求，再主动续聊，核对原补充仍在真实请求中、回答与补充身份不变。共七阶段十次请求，核对 `originals` 身份行与各阶段证据。不是把 `room` 和 `smoke` 结果相加。
- **失败怎么查**：本地 `build/e2e/smoke-<运行 ID>-*/` 或 `build/e2e/originals-<运行 ID>-*/`，云端 `chat-smoke` 或 `chat-originals` 保留三天。先看 `result.txt`、`steps.txt` 和只记录合成标识的 `requests.jsonl`，再看相应截图、界面树、测试输出和过滤日志。启动前失败可能只有 Actions 日志。只分析授权范围内的证据，修复后在新提交重跑；不在 CI 内循环改代码、推送或自动追加付费请求。

#### 单次在线验收（live）

只在获准使用测试额度后运行 `./tools/e2e.sh live --approve-one-request`。仓库所有者手动派发到已审过的 `main` 或 `feat/android-e2e`，核对完整 SHA，拒绝 Actions 重跑。断开后只用 `collect <运行 ID>` 取结果，不能因响应不明自动重发。一次手动运行最多一次付费请求，不影响 `smoke`、普通推送和装机交付。

- 为验证真实流式回复能否显示、落库并正确记量，又不把密钥交给 App，安装结束后才在独立步骤启动 `tools/e2e/live.py`。只给该步骤注入 `E2E_DEEPSEEK_API_KEY`。模拟器通过 `adb reverse` 连接运行器回环端口；只放行固定算术题，丢弃其他上下文、工具和原请求头，限定 `deepseek-flash`、关闭思考、最多 64 个输出 Token。禁止跟随重定向和重试。
- 验收界面、Room 的问答和服务端返回的输入/输出用量，须同时匹配。`chat-live` 只上传 `result.json`（提交、模型、次数、状态和计量），不上传对话、截图或原始报文。该路径不验证设备直连、DeepSeek 专属主机参数、多轮、工具调用或计费账单，不能代替可控的模拟回归。

### 后台交付不占用施工回复

1. 完成必要的本地检查。推送时记下实际推送的完整 SHA。只在装机交付时用 `workspace_shell(run_in_background=true)` 启动一次 `python3 /workspace/watch_ci_download.py --sha <完整提交SHA>`，让脚本自己查找对应的 push 运行。手动运行则先核对提交和模式，传入对应的 `run_id` 与 `--sha <完整提交SHA>`。
2. **取得任务 ID 后立即收尾。** 简报本批结果、选择的交付目的和未验项。不要在当前回答轮询、用 `workspace_shell_output` 等待或反复发进度。打包验证只在后台跟踪运行状态，不启动下载器。远程结果未出就写「待验证」，不能报通过。
3. 收到完成通知后，核对提交、运行和产物。若用户已取消交付，不再导出。仅对本次装机交付，用 `workspace_export_file` 申请将 `RELEASE_APK` 导出到 `Download/RikkaHub`，用户批准且导出成功才算已交付。失败、取消或超时就说明卡在哪一步，不重复监听、导出或自动重触发。没有后台能力时给出可追踪的 SHA 或运行 ID，不承诺已挂监听。

按需查询目标运行，不用「最新一次」代替目标提交。手动构建是单独的操作，不与查询连跑：

```bash
# sha 为本次实际推送的完整提交 ID，不随工作树后续变化
gh run list -R sakihado/rikkahub -b main -w build-fileapi-debug.yml -c "${sha:?需要目标 SHA}" --json databaseId,headSha,event,displayTitle,status,conclusion,url
```

仅在确需打包、`main` 仍指向目标且没有对应构建时，才用 `gh workflow run build-fileapi-debug.yml -R sakihado/rikkahub --ref main -f mode=release`，不推空提交。

装机里程碑让用户顺手用一两分钟，核心路径正常、体验满意即可。不要求固定 trace、截图或签字。仅出现异常时按需用 `debug_render`、`debug_trace` 等定位。体感不能替代迁移、权限等正确性测试；没测的设备或在线行为不要宣称验证过。
