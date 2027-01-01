# 跨对话调试

在调试助手的本地工具里启用「会话诊断」，然后在调试对话的会话诊断菜单中选择一个已保存的目标对话，点「允许读取」。不要在有重要数据的对话上试验删除、压缩或重新生成。可以先手动分叉，再授权分叉出来的对话。

## 权限只有读和执行

- 读：只对当前调试对话明确获准的目标生效。可读历史正文、未选中的备选消息、工具输入输出、会话配置、上下文、队列和诊断信息。**未选中与已排除不同**：对已排除的消息，`view=messages` 只给标识、排除状态等元数据，不给正文、摘要、工具详情或附件名；`view=message` 也不能按消息或部件回读原件。读取的内容可能会发送给调试助手的模型，并保存在调试对话中。撤销不会删除已经读出的内容。
- 执行：每次通过本地卡片批准具体动作，或为同一对话对临时开启连续调试（15/30/60 分钟，最多 30 次，每分钟最多 6 次）。连续授权也允许编辑、删除和更换模型，不是沙盒。改动会话配置可能使授权失效。关闭连续调试恢复逐次审批；撤销读取同时撤销执行，不能恢复已撤销的待审卡片。授权不跨进程重启。
- 批准执行不等于批准目标里的其他工具。目标请求工具许可时由用户在目标对话中处理。被委派的生成不提供跨对话诊断工具。分叉不会自动给新对话授权。已开始的生成不会因为撤销而回滚，需要停止时请主动停止。

## 示例：验证正文保护

可直接让调试助手执行以下任务：

> 检查目标对话里包含“交付约定”的消息。先报告当前保护和压缩状态，然后申请保护其正文，发送测试问题，检查实际请求里这条消息的表示方式。不要删除消息或重新生成旧用户消息。

具体协议：

1. `debug_sessions` 获得目标短 ID（例如 `d1`），不是数据库 UUID。`debug_conversation` 查运行状态，`debug_trace` 查事件顺序。
2. `debug_read` 传 `{"target":"d1","view":"messages"}`。从选中消息取得 `messageId` 和 `context.version`；列表按节点从新到旧，索引从 0 开始。用返回的 `nextOffset` 继续翻页。`view=message` 加 `messageId` 读长正文，加 `index` 读该部件原文或工具档案。
3. `debug_action` 传 `{"target":"d1","action":"context","command":"pin_body","messageId":"…","version":"…","reason":"验证正文保护"}`。参数中的标识和版本必须来自上一步。
4. `debug_conversation` 传 `{"target":"d1","requestId":"…","waitSeconds":20}`。`dispatch=accepted` 只表示受理；等 `execution=completed` 后重新读取验证。超时仅结束等待，不要重复执行。`waiting_approval` 表示目标正在等用户；`stale` 时需重新读取并核对目标。
5. `debug_action` 传 `{"target":"d1","action":"send","text":"交付约定是什么？"}`。完成后读取 `view=request`，用 `messageId` 对照 `projection` 中的表示（例如 `ORIGINAL:PINNED`）和 `messages` 中的请求结构。`ONCE` 是请求当时的临时保留，不是事后的状态。

## 能力清单

| 范围 | `debug_read.view` | `debug_action.action` |
| --- | --- | --- |
| 消息与生成 | `messages`、`message` | `send`（`answer=false` 仅添加）、`stop`、`continue`、`regenerate`、`edit`、`delete`、`select`、`fork` |
| 队列 | `queue` | `edit_queued`、`remove_queued`、`resume_queue` |
| 请求导出 | `dump`（只读已批准的导出） | `dump_request`（必须本机单次批准） |
| 配置 | `config` | `set_title`、`set_prompt`、`clear_prompt`、`configure`（模型与推理等级）、`search` |
| 上下文 | `context`、`maintenance`、`handoff`、`request`、`research` | `maintain`、`context`、`policy`、`revise`、`remove_checkpoint`、`trim`、`compress`、`compact_attachments`、`restore_attachment`、`ignore_signatures` |

- `send`、`edit` 和 `edit_queued` 可用 `attachments:[{"messageId":"…","index":1}]` 重用目标中已有的图片、音频、视频或文档。不能传入任意文件路径。编辑是替换内容，保留附件时显式提供引用。
- `config` 是下轮选择，`options.nextSearch` 和 `options.runningSearch` 分别表示普通发送与已绑定执行的搜索方式及受限内置工具，不证明实际发生搜索。诊断读取不能设置本条仅搜索。`request` 是准备好的请求。`messages.sources` 按原部件下标标出来源和接续点，`lastSource` 对应最后请求，不代表整条用量归属。工具看 `state` 和 `retired`，`UNKNOWN` 不能当成失败重做。仅对最新读取的 `canContinue=true` 回复发 `continue`（历史重新生成时不一定是最后一个节点）；历史中的待批记录不代表当前正在等待审批。同目标等待审批仍由用户处理，换目标明确继续才会关闭旧待批操作。排除的回复先重新纳入。读取不授权。
- 从**用户消息**重新生成会移除后续节点；从助手消息重新生成留在原节点的备选分支。`edit` 产生新分支。生成期间可排队或停止，历史改动应先等待空闲。
- **隔离 v2**：`messages` 的 `messageId` 仍是输入或回答候选；回答中的 `parts[].originalId` 和 `block` 指向单次响应、通知或已采纳补充的原始块。纯展示标签没有原件坐标。`request.projection` 以原件为行，用 `candidateId` 对回回答。等待、退回或仅派发未采纳的补充不随候选历史提供。任一原件被排除时，诊断不通过父卡片透露内容。`edit`、`restore_attachment`、`select` 还要传 `version`，取当前选中消息的 `context.version`，不是待切入的候选版本。旧版本失效要重读，不按标题或序号替代目标。诊断代发不支持补充。
- `delete`、`regenerate` 与 `fork` 在创建审批提案时固定删除或截尾范围、所选前缀，审批后由会话复核。删除确认还覆盖候选新增原件和待发补充修订；即便 `context.version` 未变，旧确认也可能失效。`context.origin` 只标明来源类别（本人、代发、运行时或预设等编写材料），不提供代发凭据或许可。`edit_queued` 替换指定排队项，不改变原项是否发送；预览区分外发与仅入史。出队校验原发送与本次修改的许可、目标和权限范围，撤权后重新授权不恢复旧请求。诊断修改的输入仍标为代发，不能取得继续委派或执行诊断的能力。
- `context` 对应聊天页的上下文命令。预览摘要会请求模型，归为执行。消息级操作用 `context.version`，修订交接摘要用 `branchVersion`。同一目标的依赖动作应逐个发起，重新读取版本。
- `policy` 只改显式提供的 `enabled`、`triggerTokens`、`keepRecentAgentSteps`、`targetPercent`、`expansionPercent`，不授予更改 `allowHandoff` 或严格上限的权限。`research` 中 `path` 记录参选的本地方案、比较期、增长和预计达标步数、额外前缀损失与可能的费用；不是事后账单。`choice` 另看是否通过保护和交接判断，`result` 和 `attempt` 才是后续提交、派发和报告。
- `request.inputComparison` 是本次准备时的只读对照。`baseline`、`selected` 分别是不动与最终选择，`savedTokens` 和 `savedBytes` 分开看。`recent` 仅在指定水位时出现，统计**此前**的主逻辑步，`hits / measured / steps` 是实测达标、可信报告和全部样本数；`estimatedHits` 是独立估算。`priorChat`、`priorSummary` 仅累计本轮在此次准备前已结束的请求尝试，`missing` 表示无用量，`incomplete` 包括缺价和明细不足；已知费用不是完整账单。缓存与费用未知时不按零解读。见[观测口径](mechanisms/context.md#主请求的只读对照)。
- `request` 只保留目标被观察时最近一次准备完成的模型请求结构、估算预算与投影；两组列表各取最近 256 条，每条最多列出前 64 个部件，倒序分页。纯文本 USER 行的 `sourceTextExact` 按部件与原文逐字比较；仅当选中的系统提示确有变量展开时，`systemExpansionMatches` 比较最终 System 的首段与展开值。缺失字段不代表通过，不输出正文、散列或变量值。它不是 HTTP 抓包，不代表服务端一定收到或采纳。诊断事件日志不写消息正文；模型请求结构只存在内存中。

### 事后调查上下文决定

先由用户在设置中打开「上下文策略研发记录」。它只在本机采集，不授予任何读取或执行权限；重启后开关和授权均不恢复。已写的记录可以等问题出现后再授权某个调试对话调查。撤权不能撤回已读副本。清除操作不改历史、维护结果或用量。见[保存范围](mechanisms/context.md#上下文策略研发记录)。

- 用 `debug_read({"target":"d1","view":"research","limit":6})` 从新到旧查 `events`。用同目标、可选 `stepId` 和返回的 `nextCursor` 作为 `cursor` 往前翻；一次扫描有界，空页仍可能有下一页。游标不是授权。每页复核当前授权、分支、排除和材料权限；缺少可见原件的行可能被隐藏。看正文仍走原有入口。
- 用 `prepare.policyVersion` 区分策略（`d5f1c6bb` 为 6，C07 联审返工为 7，C07.1E 为 8，C08–C09 首审为 9、定向返工为 10）。用 `stepId` 归并主步，`preparationId` 分开输入拒绝后的再准备，`attemptId` 分开真实调用。`baseline` 是不动基线，`compare`、`choice` 是实际比较和提案，`changes` 是该提案涉及的变化。核对 `review`、`result` 的 `COMMITTED` 和 `READY`，再查 `attempt`、`sample`、`read`，不要把提案当提交、把短片段回读当整批恢复。`work` 区分工作记录提交和进入准备的来源，不含正文。`staged` 仅表示已处理标记受理，随后应核对 `work.COMMITTED`。`processed` 表示该次选材中实际检查的标记原件：`HELD` 仍受限或无可行变换，`CANDIDATE` 可选但未选，`SELECTED` 进入提案。用 `changes` 和 `result` 核对是否落盘；`fallback` 是不动基线中已失效的折叠或索引，不是新计划主动恢复。
- `candidate` 的 `summaryInput` 和 `summaryOutput` 是测算的独立输入和写作目标，不是账单。对照 `choice.localTokens`、`summary` 与独立的 `attempt`；`review.accepted=false` 表示已生成但复测未采纳，截断或失败可能根本没有 `review`。`review.expanded` 是新阶段被目录遮住时局部切换焦点的编译结果，不是第二次生成。预占来源只防重，不能据此推断实际调用或费用。`decisionCopy` 以原件和工作决定锚点的版本标明正文引用是否仍被采用；任一端不可见时该行也不可读。用 `work` 核对决定是否仍在使用，用 `read` 核对后续取回了什么范围。
- `retainedSinceMs` 指目标最早保留的分段起点，`lossesThisProcess` 只提示本进程已知丢弃或滚动，`incompletePage` 提示残行等缺口。它们不能证明日志完整。未评估、缺报、无法计价都不能算零。记录不含工具载荷、路径、原始异常或报文，不是账单、抓包或 `debug_trace` 的补录。

### 请求结构与导出不是同一权限

先用 `view=request` 判断是否选对消息、协议材料与预算。只有结构不足以解释问题时才考虑 `dump_request`。它必须经本机单次批准，连续执行授权不能替代；导出已有捕获，不重新发送模型请求。没有捕获或只捕获到一侧时，不推断另一侧的内容。

- `projectedStep` 是编译后的请求投影，`outboundHttp` 是捕获到的出站请求表示。即使做过敏感字段遮盖和大块媒体折叠，仍可能含消息、提示词和工具内容，不是匿名样本、原始网络字节或服务端收据。
- 按回执的 `delivered` 判断去向：`workspace` 写到**观察方**可用的本地工作区，`paginated` 先返回预览，如有 `nextOffset`，用 `debug_read(target, view="dump", requestId=dumpId, offset=nextOffset)` 续读。不要为翻页再次请求导出。撤销授权不删除已经写出的文件或已读出的副本。

核对实现看 `DebugRead`、`DebugRequestCapture`、`ChatDiagnostics` 和 `CrossSessionCoordinator`，用合成请求验证权限和回执，不把真实导出提交到仓库。

### 手动维护计划

- `options.intent` 可指定 `CLEAN_TOOLS`（保留对话）、`FINISHED`（已完成的工作）或 `TARGET`（`goal=SIZE` 整理到指定历史规模，或 `RELEASE` 释放指定量，均传 `tokens`）。`CLEAN_TOOLS` 默认保留工作集；只在该方式下可用 `moveCompleted=true` 纳入近期与推断活跃项，再另传 `includeActivated=true` 才纳入 Agent 显式激活项。`TARGET` 可设 `toolsOnly=true`，不省略附件、不动正文、不调用模型。两种允许正文交接的方式可独立选择 `includeRecent`、`includeAttachments` 和 `focus`。不兼容选项会被拒绝。
- `before`、`target` 和 `shortfall` 是历史估算。`tools` 分列所选工具构成与本地处理后整份历史仍带的参数、结果和引用；`readBack=false` 时不要承诺目标能回读。`rows` 分列结果引用、短记录、索引及未选理由。批量预览免费，不代表执行或成功；有偿新方案须用同一参数和 `version`，另传 `confirmModel=true`。`started` 只表示已启动模型任务，实际结果查回执及维护记录。

先 `debug_read(target, view="maintenance", options={...})`，只返回本地预览：`rows` 中的 `messageId`、消息编号、`phase`、可切分的 `cuts` 和选中项数，及整体 `counts`、`reason`、`requiresModel`、预计 tokens 和版本。行按原顺序分页，版本不依赖分页。排除项不参与。例：`options={"intent":"TRIM_ONLY","scope":"ALL","keepTurns":1,"keepSteps":3,"goal":"RELEASE","tokens":8000}`。

- v2 维护 `rows` 是当前可用的原件，不是气泡。优先成对使用同一行的 `messageId`、`cuts`（原件内块数）。指定回答候选的 `MESSAGE` 作用于整组；若用候选坐标的 `BATCHES`，只接受可对应到完整响应的截止位置。确认必须复用预览的目标、选区和版本，不能沿用另一次预览的编号。
- 为兼容旧端，省略 `intent` 仍为 `SMART`，同时保留 `TRIM_ONLY` 和 `HANDOFF`。`scope` 默认 `AUTO`，或 `ALL`；`BEFORE`、`MESSAGE`、`PHASE`、`BATCHES` 要求 `messageId`，阶段用结束消息，批次还需 `throughParts`（取自该回复的 `cuts`，不是工具序号）。`protect` 为本次额外保护的消息 ID 列表，`protectActive` 默认 true，`includeAttachments` 默认 false。
- `compactReads=true` 只适用于 `TRIM_ONLY` + `MAX`、保护活跃资料且不省略附件。预览的 `indexedCalls` 是将共用索引的操作数，不是索引数。旧方式未指定时不启用；`CLEAN_TOOLS` 选 `moveCompleted` 时随之启用。
- `goal` 为 `AUTO`、`MAX`、`RELEASE` 或 `SIZE`，后两者要求正整数 `tokens`。交接可附 `focus`。执行另需授权：`debug_action(target, action="maintain", options=原选项, version=预览版本)`。智能计划显示需要模型时，确认费用后额外传 `confirmModel=true`；明确的 `HANDOFF` 自身即申请模型调用。预览版本不是授权。失效后重新预览，不自动重试。
- 调用 `debug_conversation` 检查执行终态，模型任务由目标压缩任务报告完成，不把调度成功当作写入。`debug_read(view="context")` 的 `maintenance` 含主 Agent 请求的交接结果，`followUp` 是维护后缓存读和回读次数，不包含历史参数。旧命令的 `keep` 仍是可见消息数。

## 维护约定

业务变更走 `ConversationAction` 和 `ChatService.submit/perform`，复用已有的会话、存储、队列、重试和生成流程。`DebugOperation` 负责外部参数，不能接受任意序列化消息、授权或服务方法名。扩展动作时显式定义允许的参数、审批对象、忙碌条件和回执完成时机；纯读取走 `debugReadView`。

`messages` 的 `explicitActiveRefs` 只统计当前分支已提交的主动引用；`automaticActiveParts` 独立统计客户端推断的活跃部件，两者可能重叠。`sessionAction` 是请求动作，`sessionChange=committed` 才表示找到匹配版本与结果坐标的提交；`unknown`（含只读查看）不能推断成功或失败。
