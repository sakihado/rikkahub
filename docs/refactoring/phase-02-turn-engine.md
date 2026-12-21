# Phase 02 · 会话双速状态、TurnEngine 与统一门面

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[01 安全与持久化](phase-01-safety-persistence.md) · 下游：[03 工具与工作区](phase-03-tool-workspace-runtime.md)

**当前批次：02A · 等待 01 验收。** 此阶段结束即为可独立交付的本地内核。目标是只有一个执行循环、一个产品层写入者、一个可等待的持久化屏障。不要为了架构图增加平行状态树。

## 1. 边界与源码入口

**不做**真实 ACP、工具并发、DSL 全迁移、RP 清理、Provider 重写、双速 SSE 新协议或跨会话租约重设计。保留当前通知、诊断、压缩、标题、建议与记忆调度，07 再拆协调器。02 完成前 Web 必须仍可见流式内容。

从 `app/src/main/java/me/rerere/rikkahub/` 追踪：

- `service/ConversationSession.kt`、`ConversationSessionManager.kt`、`ConversationAction.kt`、`ConversationInbox.kt`、`ChatDraftManager.kt`。列出所有 `state.value`、`update`、`tryUpdate`、`flush`、`updateMetadata`、`replace`、`setJob` 调用；区分产品读取与展示读取。
- `service/ChatService.kt`：初始化、发送/继续/重新生成、断点、审批、`runTurn`、`markInterrupted`、`persistInterruption`、`finishGeneration`、队列派发、调试提案。`data/model/Conversation.kt` 的 `upsertMessage` 与 `ConversationMessages.kt` 的审批、删除、分支、恢复规则。
- `data/ai/ChatRequestFactory.kt`、`UsageRecorder.kt`、`service/SessionContext.kt`；`ai/src/main/java/me/rerere/ai/agent/{Agent,AgentLoop}.kt`、`ui/{Message,UIMessagePart,StreamChunkHandler}.kt`。核对 `prepareStep`、`previewStep` 与 `finishStep` 的差别。
- `ui/pages/chat/{ChatVM,VoiceMode,VoiceSessionController}.kt`、`web/routes/{ConversationRoutes,EventsRoutes}.kt`、`service/ChatNotificationManager.kt`、悬浮窗、前台服务、`di/AppModule.kt`。先 `git grep -n 'ChatService' -- '*.kt'`，不要仅按类名猜边界。

## 2. 02A · 分离展示与提交

**MUST**：`ConversationSession` 仍是唯一权威。`committed` 表示已由产品操作接受的内存状态，`lastWritten` 是最后成功写入的基线，二者不必瞬间相等。`preview` 是可丢弃的展示覆盖层，不是第二份 `Conversation`。只在持久化成功后对外确认需要耐久性的提交。

**SHOULD**：用 `committed: StateFlow<Conversation>` 和 `preview: StateFlow<TurnPreview?>` 暴露只读流。`TurnPreview` 至少能定位会话代次、当前任务/轮次、目标节点、消息、对应提交版本和完整 `UIMessage`。同一轮中按 ID 合并，不能假设目标一定在列表末尾。历史回复重新生成时保护旧分支；切换分支后旧流不能写到新选中消息。校验代次和目标要在实际更新处，不只在挂起前。

| 动作 | 允许改变什么 | 验证重点 |
| --- | --- | --- |
| 流式文本、思考、参数拼接、只读工具开始计时 | 当前预览、进度或通知 | 提交树引用不变，节点写入为零；Android 不为每个 chunk 重算整树和上下文 |
| 标题、置顶、收藏、策略更新、回收 flush | 当前已提交状态的目标字段 | 不把展示合成结果反写，不吞并更新的元数据 |
| 同步 checkpoint | 校验目标，提交该次精确快照并等待 01 的写入 | 成功后解除对应覆盖；新到的预览不能被旧确认清除 |
| Stop / 网络失败 / 截断 | 仅显式中断收尾可接受当前安全的部分输出 | 保存可展示内容不等于批准工具或推进可重放范围 |
| 删除、撤销、任务替换 | 停止/等待约定任务，替换代次，清理所属预览 | 迟到事件、旧 finally 和回调均不能影响后继任务 |

**迁移次序**：先建立会话能力和隔离测试，再在同一可交付批次接通生成写端与展示读端，或保留旧路径未切换直至两端齐备。展示兼容投影只能在 UI/Web 边缘生成，不得传给持久化、上下文、导出、搜索、诊断执行或工具。Web 过渡期可用旧 DTO 适配，记录临时开销与 07 移除点。

锁与取消：绘制实际挂起点。保留 `initializationMutex`、`writeMutex` 与会话 monitor 现有顺序；不要在 monitor 内挂起、持锁等待依赖同一锁的任务或跨网络持写锁。保留 `replace` 等待任务、`expectedIncarnation` 锁内检查、引用计数、`activeJobs`、审批排队与 `jobToken` 所有权。`NonCancellable` 仅用于必要收尾，不包裹整个执行。

## 3. 02B · 包住 AgentLoop，不重写它

**SHOULD**：`TurnEngine` 负责绑定宿主、选择后端、顺序归约和一次收尾；`LocalModelBackendAdapter` 只运行已有 `runAgent`。后端输入是该轮请求和受限能力，不给可写 Session、DAO 或 Repository。`TurnBackendKind` 可区分 `LocalModel` 与 `Acp(backendId)`；运行、取消、可选对账是职责而非固定签名。首个后端不必实现空 ACP 方法。

语义对照（不要求新增一组包装类）：`BackendTurnRequest` 只携带本轮必要输入；`TurnEventReducer` 是宿主内唯一归约点。若 `run` 返回 `BackendTurnResult`，须与事件约定唯一终态来源；`TurnCompletionReason` 不能丢审批、暂停与截断原因。`cancel(turnId)` 幂等；`reconcile(conversationId)` 返回对账提议 `BackendReconciliationResult`，不能自行写库。

```text
Backend.run(request, emit: suspend (TurnEvent) -> Unit)
  → 宿主检查 conversationId / incarnation / turnId / 任务与目标身份
  → 顺序归约 preview、显式决策、checkpoint 或终态
  → checkpoint 返回 = 对应写入成功且已校验；失败向上传播
```

### 真实事件映射（MUST）

| 既有信号 | 目标语义 | 禁止的简化 |
| --- | --- | --- |
| `AgentEvent.MessageUpdated` | 接收富快照。它既可来自流式 `preview`，也可来自 `update` 后紧接 `onCheckpoint`、审批变化或计时。前者走 `PreviewUpdated`，后续提交以明确的屏障/结束信号为准。 | 看到更新就写库，或丢掉所有非 checkpoint 更新。 |
| `AgentHooks.onCheckpoint(message)` | `StepCheckpointed` 携带精确 `UIMessage` 和原因。校验并同步写入，确认实际目标与内容后才执行 `SessionContext.onDurableStep`。 | `flowOn` 缓冲、异步队列先返回、读任意最新预览代替参数。 |
| `AgentEvent.Finished(AwaitingApproval)` | 显式提交含 pending 决策的消息，发出 `ApprovalRequired`；保持审批卡、队列阻塞及本机调试提案约束。 | 仅等下一次 checkpoint；把等待当成功或继续执行。 |
| `Finished(Completed / StepLimitReached / Truncated / Paused)` | 记录精确原因，按各自规则暂停、续跑或结束。只有真正完成才触发完成后的标题、建议与记忆整理。 | 抹平为 `Completed`；`run` 返回和终态事件各结算一次。 |
| `Retrying(RetryAttempt)`、`UsageRecorded(TokenUsage, TurnUsageScope)` | 保留现有重试和进度。`UsageRecorded` 如需使用，标明请求、来源与统计口径；保留 `UsageRecorder.wrap` 的独立计量，不重复入账。 | 持久化/收集器异常当网络重试；子任务改父 `lastUsage`。 |
| `CancellationException`、普通异常 | 区分 `Cancelled` 与 `Failed`，在可控收尾内处理当前部分消息、`stopReason`、未决工具和通知；取消继续向上传播。 | 吞掉取消、旧任务清新预览、无输出时凭空新增空回复。 |

**保真**：不得将已组装消息拆成字符串重拼。保留 `Reasoning.signature` 等签名信息、`encrypted_content`、`origin`、`ServerTool`、`UIMessageAnnotation`、图片、`Notice`、`stepCount`、工具批次、调用 ID、执行标记和模型用量。`previewStep` 的可视化结果不回灌成下一步骤的原始输入。

**三条时序必须有可控挂起测试**：

1. 副作用工具：准备执行 → `outcomeUnknown=true` 同步提交 → 才能执行 → 结果与清除标记再提交。前一屏障失败，执行计数必须为零；中间崩溃重启不得自动重放。
2. 停止或失败：锁定该轮目标 → 从已确认部分及本轮有效输出构造中断快照 → 结束思考并保留安全边界 → 等写入 → 释放本轮槽位。首个 checkpoint 前也要能保存已展示正文；不能把半截参数变成可执行调用，不能把 `committedPartCount` 机械设为 `parts.size`。进程硬杀只能保证最后成功屏障。
3. 审批恢复：待审批状态先可恢复 → 用户决策只作用于正确分支和仍 pending 的调用 → 决策持久化 → 才续跑。保留 `Answered`、`Denied`、新鲜本机提案与已消费防重放。一次合法续跑只进入一次循环；不要叠加旧收集器。

## 4. 02C · 统一客户端入口

**SHOULD**：从 `ConversationAction` 提取 `ConversationFacade`，语义为初始化/引用获取与释放、`submit(Immediate)`、`perform(action)`、观察 committed/preview、任务状态和错误。`initialize` 可返回 `ConversationSnapshot`，`perform` 返回 `ActionResult`，`observeCommitted/observePreview` 对外只读。保留 `requestId` 与立即占队列/任务槽的调用时机。旧 `ChatService` 可内部委托，不能变成一组无边界的整对象转发。

先核对 Android、语音、Web 的真实调用方，按入口迁移；SSE 连接断开必须释放引用。局部订阅活动消息，稳定节点不因每个 token 重算；语音播放、通知、后台 Notice 只触发既定次数。上下文维护仍发生在 `prepareStep` 前，不能在回复结束补跑一轮。单独记录尚依赖旧服务的内部协调者，交给 07。

## 5. 验收与回滚

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **02A 建议**：[E2E-MSG-001](acceptance.md#e2e-msg-001)、[E2E-RUN-002](acceptance.md#e2e-run-002)。用户看见流式正文时，普通 `debug_read` 可能只看见已提交消息，这是允许的。不得为观测而把 preview 并回持久树。
- **02B 必验**：[E2E-RUN-002](acceptance.md#e2e-run-002)、[E2E-RUN-003](acceptance.md#e2e-run-003)、[E2E-TOOL-001](acceptance.md#e2e-tool-001)、[E2E-QUEUE-001](acceptance.md#e2e-queue-001)；分别核对中断正文、可续断点、审批和排队。精确取消点、屏障失败与真实调用次数保留可控挂起和独立计数测试。
- **02C 必验**：[E2E-RUN-001](acceptance.md#e2e-run-001)、[E2E-WEB-001](acceptance.md#e2e-web-001)，补用户真实语音、滚动与草稿操作。阶段收口在最终候选补齐 [E2E-MSG-001](acceptance.md#e2e-msg-001)、[E2E-CTX-003](acceptance.md#e2e-ctx-003)，与 00C 三卡对照；复核前面切换点的结果仍适用。

### 独立检查与收口

- [ ] 00 的失败保存、慢写取消、分支切换、断点双击、任务替换、并发元数据、审批排队、删会话防复活均有命中证据。补测边生成边 flush、无首步即取消、旧预览迟到、检查点失败、进程重建、上下文压缩与一次性恢复。
- [ ] 同一请求的旧/新离线轨迹对照：工具执行与用量次数、签名与终态一致。测固定数量 chunk 下的 committed 发射、节点写入和展示更新次数，不以流畅观感代替计数。
- [ ] Android 验证滚动锚点、输入草稿、切会话、重新生成历史分支、Stop、审批、语音与通知；浏览器验证同时订阅、重连、生成结束和引用释放。真实设备/进程与 JVM 结果分开记录。

```bash
./tools/fast-check.sh ai
./tools/fast-check.sh app --tests '*ConversationSession*' --tests '*ConversationInbox*' --tests '*ConversationCheckpoint*'
./tools/fast-check.sh pre-push --with-web
```

补跑新增 Engine/Reducer 测试并核对默认门禁。**回滚顺序**：调用方 → 后端切换 → 会话适配。关闭新写端后才能恢复旧写端，不允许双跑对照真实副作用。保留 01 的安全保护与增量写入；旧读端不能把合成预览传进持久化。

### 最新交接

- 最近完成 / 提交：无。设计偏差与验证证据：尚无。
- 尚待验证：02A 双速隔离、02B 时序与保真、02C 双端和语音。
- 下一步：复核 01 的实际写入签名和 00 的失败/取消基线，盘点所有会话读写者，先写隔离测试。
