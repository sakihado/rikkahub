# Phase 06 · 产品级子代理与只读工具并发（选做）

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 依赖：[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md)，子执行另核对 [05](phase-05-prompt-compiler.md)

**当前批次：待决策 · 不默认启用 06A 或 06B。** 此处的子代理是产品功能；施工仍由一个主线模型完成。两个批次互不依赖，均不是 [07](phase-07-coordinator-web.md) 的前置。未获批准保留现有记忆整理与串行工具。

## 1. 先决定要解决的问题

| 候选 | 何时值得做 | 何时停下 |
| --- | --- | --- |
| 06A 子执行 | 已有确定的独立委派任务，或复用能减少记忆整理的重复执行逻辑 | 只能通过开放嵌套审批、复制聊天管线或增加父会话写入者才能运行 |
| 06B 只读并发 | 固定负载显示连续独立只读调用等待明显，取消与逐工具保存已有可靠基线 | 工具存在顺序依赖、收益不足，或无法证明完成结果在取消下仍然安全 |

启动前记录串行耗时、工具数、检查点次数、峰值并发和失败/取消轨迹。分别确认范围和回退开关。**不做**通用多 Agent 调度平台、任意递归、跨工作区委托、自动提权或副作用并行。

源码入口：`app/src/main/java/me/rerere/rikkahub/data/ai/{MemoryConsolidator,MemoryConsolidationScheduler,UsageRecorder}.kt`、`data/ai/tools/MemoryTools.kt`、`data/ai/history/`、`data/db/dao/MemoryConsolidationDAO.kt`、`service/ConversationSession.kt`；`ai/src/main/java/me/rerere/ai/agent/AgentLoop.kt` 的审批、执行、工具归并及 checkpoint。查 02 实际宿主、03 权限求值、05 上下文编译与 `MemoryConsolidatorTest`、`MemoryConsolidationSchedulerTest`、`UsageRecorderTest`。

## 2. 06A · 先验证内存宿主，再考虑开放工具

**SHOULD**：`SubagentRuntime` 通过 `EphemeralTurnHost` 持有独立运行态和预算，复用 `TurnEngine` 与本地 Backend；有明确需求且 04 已验收才开放 ACP 子执行。宿主在内存并不代表允许丢失副作用屏障。无法提供可靠的外部持久化边界时，不能给它增加副作用能力。

### 06A.1 记忆整理作为试点

先固化现有选择范围、启用条件、模型与推理等级、工具集、待处理轮次、写入路径、失败重试和游标推进。保留 `UsageSource.MEMORY`，不产生聊天气泡或额外生成任务，不读取排除材料。只替换运行机制，不改整理策略。使用脱敏输入对比写入与调度结果，不双跑真实写操作。试点失败可回退原整理入口，不影响聊天。

### 06A.2 主模型可见的 `subagent` 工具

试点稳定且维护者明确批准后再开放。`AgentProfile` 的目标语义为 `id`、系统提示、`admits(traits, toolId)`、`maxSteps`、`tokenBudget`、独立超时和模型选择（`INHERIT` / `FAST` / 显式模型）。首版以最小只读白名单为起点。以下四项均为 **MUST**：

1. **上下文与计量**：子轮有独立 ID、`ContextManager`、水位、步数、费用/超时边界和最小输入。按调用与模型记录 `UsageSource.SUBAGENT`；需要展示时将 `subagentUsage` 独立汇总。子模型用量不叠入父单模型 `usage`，绝不覆盖父 `lastUsage`。重试、失败及取消不得重复记账。
2. **权限**：角色白名单与父能力、有效授权取交集。目录筛选和执行时均拒绝 `subagent` 自身、别名、`crossConversation` 与所有需交互的工具。只允许实际门控为 `Proceed` 的调用；执行前条件变化则停止，不把请求提升成父审批。无法约束的远端能力不启用。
3. **取消与环境**：子执行是父工具协程的结构化子任务。父 Stop、超时、删除、替换或失去工作区时停止模型、命令与桥接，等待必要收尾；子任务不得换根、扩大挂载或继承多余宿主权限。不得用独立全局 Scope 逃逸。
4. **归档与恢复**：以父 `conversationId` 归档工具大输出与 `SubagentTranscript`，按子轮区分引用。父消息只接收有界结果和可追踪引用，分叉/删除按引用管理。中断后只有已证明只读且获准的任务可以重跑；将来若支持副作用，先有 `outcomeUnknown` 持久屏障与用户裁决路径，不能凭空推断成功。

## 3. 06B · 连续授权只读批次

**MUST**：保留既有本地整批审批语义。只对相邻、已授权、独立、所有者正确、`traits.readOnly == true && gate == Proceed` 的调用分组。无法确认、共享会变化的输入、依赖前一步结果、交互、跨会话或有副作用的工具都切断分组；不得越过写操作提前读。不能把已记住的高风险确认直接当成并发许可。

**SHOULD**：每轮上限 4（如 `Semaphore(4)`）。工具等待不持消息锁。结果按稳定调用身份（消息、step、toolCallId）合并到**最新**快照，保留模型原始声明顺序。归约与确认由单一写端串行协调；每完成一项即触发独立增量 checkpoint，不能等整批结束。不要并发向只允许单协程的流直接 `emit`。

```text
只读 R1 R2 R3 → 写 W → 只读 R4 R5
R2 先返回 → 只提交 R2；R1/R3 尚未完成仍有各自槽位
全组确认 → W 写前屏障成功 → W 执行 → W 结果确认 → 才能开始 R4/R5
```

取消时停止新派发、取消尚未完成的任务，保护已经返回且移交提交的结果；不能因旧快照覆盖新结果。持久化失败阻止后续副作用，保留最后可靠状态并报告失败。撤销会话后受 `incarnation` 保护，不能为了补保存复活已删会话。业务工具错误按既有语义返回模型，协程取消不伪装成业务错误。

## 4. 验收、回滚与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **只验已批准并启用的路径**。06A 主模型工具、06B 并发各自必验 [E2E-AGENT-001](acceptance.md#e2e-agent-001)；用不同样本和两行报告。06B 加 [E2E-RUN-003](acceptance.md#e2e-run-003)，核对取消后已完成的工具结果。只做记忆整理试点时，使用调度与记忆写入测试，不为了验收打开子代理工具。
- 子代理预算、`lastUsage` 隔离、并发峰值、写前屏障及子进程存活必须独立验证。若全部暂缓，不创建目标、不产生调用。

### 独立检查与收口

- [ ] 06A：记忆整理输入/输出、失败重试和原计量不变。父模型与子 Fast 模型的水位分别断言；子超时、拒绝递归、拒绝诊断、工作区越界、父级停止及归档分叉/清理有独立证据。
- [ ] 06B：用可控挂起点覆盖 1/4/5 个只读调用、逆序完成、读写交错、审批变化、单项失败、提交失败、取消与删会话。断言最大同时运行数、原排列、每个结果唯一提交及恢复结果；固定工作量比较串行与并发，不能只测理想路径。
- [ ] 各自验证关闭新能力后旧消息、计量与归档仍可读，未决任务已妥善结束。无可衡量收益可退回串行，不保留两套长期跑的循环。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*MemoryConsolidat*' --tests '*UsageRecorderTest' --tests '*ConversationSession*'
./tools/fast-check.sh pre-push --with-web
```

只对已启动子项执行对应检查，另跑各自新增测试和受影响模块。若整体暂缓，只记录决策和重启条件，不虚构测试结果。

### 最新交接

- 最近完成 / 提交：无；未授权启用任何子项，尚无测量或验证记录。
- 待决策：分别选择 06A 试点、06A 开放、06B 或暂缓。分开记录触发需求和回退方案。
- 下一步：核对当前串行与记忆基线，提交范围建议；若获准暂缓，按总纲移交 07。
