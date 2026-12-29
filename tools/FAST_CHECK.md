# 检查与交付速查

从仓库根目录运行 `./tools/fast-check.sh <scope>`。迭代选最小相关范围，交付检查按代码批次算，不按推送次数算。

| scope | 实际覆盖 |
| --- | --- |
| `app`（默认） | GitHub Debug Kotlin/KSP 编译与 [App 核心组](app-core-tests.txt)，不是全部 App 测试 |
| `ai` | Model、Engine、Runtime、AI 单测，不编译 App |
| `resources` | App 资源链接与必要的 Manifest 处理，不打包 |
| `web` | React Router 类型生成、TypeScript 和 SSE 测试，不运行 Gradle |
| `pre-push` | 先验 Kotlin 导航表，再验 Model、Engine、Runtime、AI、App、资源、AndroidTest Kotlin 编译与测试资产合并；桌面默认含 workspace，ARM64 默认不含 |

即使只改 Kotlin，删除或移动符号也会让[代码导航](../docs/code-navigation.md)失效。`pre-push` 在 Web 和 Gradle 前用 Python 3 运行 CI 同一项导航表检查；失败按 `feature`、`entry` 和文件定位，更新到实际入口。它不递归运行整套 wrapper 测试。

设备组共用测试 APK。即使只改正式代码，一个回调签名变化也可能让三组在运行前一起编译失败。因此在同一次 `pre-push` 中检查设备测试源码和资产生成、合并，不按 `androidTest/` 是否改动来跳过。**不打包、不启动模拟器**，不能证明运行时能读到夹具；改动夹具或打包规则时另核对合并产物并跑对应设备组。

```bash
./tools/fast-check.sh app --tests '*ConversationSessionTest'
./tools/fast-check.sh :ai:engine:test --tests '*AgentLoopTest'   # ai --tests 只过滤具体协议模块
./tools/fast-check.sh :ui:testDebugUnitTest --tests '*DataTableLayoutTest'
./tools/fast-check.sh pre-push                    # 新代码批次交付前，含分叉合并或冲突解决
./tools/fast-check.sh pre-push --with-web         # 改了 web-ui 则用这条替代上一条
FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push
./tools/fast-check.sh :speech:test                # 涉及时补跑未覆盖的模块
```

`--tests` 会替换默认过滤，不能用来代替交付检查。新增测试确认实际入组；改 wrapper 或[代码导航](../docs/code-navigation.md)跑 `python3 -m unittest discover -s tools/tests -p 'test_*.py'`（和 CI 一致）。`--help` 查参数，`--plan` 和 dry run 不算验证。

- 只调 CI 或只改文档不用 Gradle；文档审 diff 和 `git diff --check`。`src/` 下打包的内容按代码处理。
- 已验证的相同 Git tree、检查范围和构建输入可复用结果。纯分支晋升仅在原目标为源的祖先、结果树与源相同且工作树干净时免重跑。无法确认就跑检查，不能把跳过说成通过。
- wrapper 管理本工作树的锁、`--no-daemon` 和日志（`git rev-parse --git-path fast-check-logs`）。跨工作树仍要串行。保留缓存和内存限制，不例行 clean、全仓格式化或本地 Release/AAB/R8；只格式化改动文件。环境相关的进程/设备测试留给对应环境，不撤 CI 检查。

## CI 和装机

**推送前由施工 Agent 判断交付目的。** 用户明确要求优先；否则看本次目标、上次实际交付以来的累计变化，以及现在装机能获得什么收益或验证什么。不要只看最后一笔提交、改动量或是否到达批次终点。最后只补了测试，也可能正好完成了值得试用的功能。

| 目的 | 何时选 | 末次提交与后续动作 |
| --- | --- | --- |
| 仅验证 | 内部重构、中间批次、仅工具或测试等，尚无独立装机价值 | `[verify]`（兼容 `[no-apk]`），不挂下载监听 |
| 打包验证 | 需要确认 Release 能构建，例如大规模模块迁移后，但无需装机 | `[apk]`，核对远程构建结论，不下载、不导出 |
| 装机交付 | 用户要包、约定实机验收、修复用户正在遇到的问题，或已有可直接体验的收益 | `[apk]`，主动后台下载，完成后申请导出 |

[工作流](../.github/workflows/build-fileapi-debug.yml)按 `main` 推送的路径过滤，命中忽略规则的纯文档不触发。对会触发的推送，在末次提交显式选一个标记；无标记仍默认 Release，只作兜底。测试通过后才打 ARM64 Release 包，需要同时构建 Debug 时改标 `[both]`。手动运行以指定模式为准，`compose` 含模拟器验证，不产出交付包。构建模式不能代替交付目的：有 APK 不等于要导出。

### 业务验收选择

- **普通批次**：先过本地准入，按本批可能破坏的行为选下表对应组，可不派、单选或组合。普通设置、独立 UI 或纯算法调整优先常规 CI 和针对性回归；改设备测试框架要验证受影响的组。先按候选 SHA 和组别查已有运行；匹配的报告核对后复用，仍在跑的记下运行 ID，待结果出来再核对，不重复派发。
- **重大里程碑**：涉及会话执行与历史存储的跨组件重构收官，在同一最终候选 SHA 上核对常规 CI 和 `room`、`smoke`、`originals` 三组结果，另补专项指定场景。中间提交可以待验；指定场景失败、跳过、缺报告都不能算通过。全套不含 `live`，也不是每次 push 或 APK 发布的门槛。
- **例如 H05**：调旧库迁移样本时先验 `room`；正式替换会话执行和存储路径、准备收官时才必须在同一候选上验三组。设备测试只覆盖列出的场景，不能替代常规 CI；常规 CI 也不证明设备升级成功。
- **结果分开报**：Actions 中 `verify` 是常规验证，`release` / `both` 含打包，`E2E / …` 是设备验收。失败先看实际停止的步骤，区分构建、业务回归、测试代码或夹具、基础设施；证据不足写待定位。相同 SHA 的同一前置错误合并说明，不把没执行的场景报成业务失败，也不靠自动重试消除失败。

行为保持型重构先在原实现固定同一场景的基线（请求、实际派发、存储、重开），验收时说明有意变化；不因改了类名就重写预期。

| 要证明什么 | 优先用什么 | 不能替代什么 |
|---|---|---|
| 算法、状态、授权、实际派发次数和失败分支 | 模块测试；跨组件用真实业务入口配可控模型、工具和故障点 | 点击页面不能证明恰好一次派发 |
| Android 上历史原件重读、事务、回滚、索引 | `./tools/e2e.sh room`，隔离运行 `OriginalHistoryRoomTest`、`ConversationRepositoryTransactionTest`、`DatabaseBackupTest`、`BackupManagerTest` 和 `HistoryUpgradeTest`，按冻结 Room 41 与备份副本核对转换、失效上下文坐标、迁入编辑与重答、分叉和 v2 待审批备份重开 | 不代表日用库已切换 |
| 聊天、排队、停止、编辑、恢复、冷启动、断流与 502 | `./tools/e2e.sh smoke`，完整 Debug App 和本机模拟模型 | 不证明[隔离 v2 已走生成链](../docs/message-history-design.md#h04-从实际消费者撤下聚合回复的写入职责)，也不证明待发队列跨进程保留 |
| 隔离 v2 页面、生成、补充与强停重开 | `./tools/e2e.sh originals`，正式数据库装配，复用下述聊天脚本 | 不含 v1 导入、真实供应商或日用库切换 |
| 聊天列表布局及组件交互 | Actions 的 `compose` 模式 | 不证明完整会话行为 |
| 真实流式回复和用量 | 独立授权的 `live`，见下文 | 不替代确定性的回归 |

`room`、`smoke`、`originals` 的工具预检只跑 `test_e2e.py`，仍安装依赖并随 App 构建内嵌 Web。完整工具回归与 Web 类型/SSE 检查由常规 CI 负责；设备组成功不能抵消常规 CI 失败。

设备组在已推送且干净的分支手动触发，依赖已登录的 `gh`、`jq`、Python 3。`room`、`smoke`、`originals`、`live` 不运行常规 Gradle 单测或发布任务，不代替 `pre-push`。长任务放后台。复核基线、候选版本、实际用例和未验项；测试环境故障与业务失败分开处理。`room` 按类名和方法核对实际 XML，缺项、跳过、重复、失败均不通过，报告见 `build/e2e/room-<运行 ID>-*/`。

**取回报告不重跑。** `./tools/e2e.sh collect <运行 ID> [完整 SHA]` 默认核对 HEAD；工作树已推进时指定原提交，不取「最近一次」。按受测提交的校验脚本版本选择本地兼容规则，不能凭缺少文件或阶段降级。旧版四请求只按当时记录的用户输入或交错历史验收，不证明断流、502 或错误卡检查通过。未知版本保留报告，改用匹配的可信工作树复核；不要因此重新派发，尤其是 `live`。更新报告契约时同步核对 `tools/e2e.sh` 与工具回归。

### 云端聊天 E2E

- **为什么提前做**：在内核重构中，以用户实际操作和真实出站请求约束行为，不把测试绑在某版会话内部结构上。`ChatSmokeTest` 启动完整 GitHub Debug，在一次性模拟器中通过 UI Automator 操作；首阶段写入合成会话与模型配置，故障阶段按场景切换网络重试，复用 `app/src/mock` 下的本机模型服务，不读账号或模型密钥。不要把 `tools/e2e/run-smoke.sh` 指向开发设备。
- **聊天与停止**（`chat → restart`）：第一轮完成，第二轮收到片段后由服务器保持连接。连续排两条，点停止后要同时观察到服务端断连和队列暂停；改第一条再恢复。核对四次出站的问答顺序，停止时的正文仍在，旧稿未发，新稿只开一轮。全部发完后强停再启动，查原会话、Room 顺序与 `CANCELLED`；不验证尚未发送的队列能否跨进程恢复。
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
