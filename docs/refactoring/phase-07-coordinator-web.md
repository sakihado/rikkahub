# Phase 07 · 跨会话协调、双速 SSE 与类型一致性

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[01C](phase-01-safety-persistence.md)、[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md) · 不依赖 06

**当前批次：07A · 等待前置验收。** 07A 与 07B 独立交付，07C 是可选的开发工具。若已接 ACP 或子代理，加入来源隔离测试；未接入则用离线事件检查默认拒绝。

## 1. 范围与源码入口

目标：从 `ChatService` 移出跨会话调度，用已分离的会话状态减少每个 chunk 的跨端工作。**不做**新的远程控制能力、扩大租约范围、重写 Web UI、重建第二个会话池或为生成 TS 暴露内部模型。

- 读 `docs/conversation-debugging.md`。App `service/` 的 `ChatService.kt`、`ChatDiagnostics.kt`、`ContinuousDebug.kt`、`DebugActions.kt`、`DebugApproval.kt`、`DebugRead.kt`、`DiagnosticJournal.kt`、`ConversationAction.kt`、`ConversationSessionManager.kt` 和 02 的实际门面。检查 `dispatchDebugRequest`、提案注册、`debugScopeKey`、配额扣减与目标回执。
- `app/src/main/java/me/rerere/rikkahub/web/` 的 `WebApiModule.kt`、`routes/{ConversationRoutes,EventsRoutes,ConversationDiff}.kt`、`dto/WebDto.kt`。区分全局 `/api/events` 与单会话 `/api/conversations/{id}/stream`。前者保持 01C 的脱敏合同。
- 读 `web-ui/AGENTS.md` 后核对 `web-ui/app/services/{api,events}.ts`、`routes/conversations.tsx`、`stores/`、`types/{dto,parts,conversation,settings}.ts`、`components/message/` 与 `web-ui/package.json`。历史说明和路由不一致时以真实注册点为准。

## 2. 07A · 平移协调器，不改变授权语义

**SHOULD**：`CrossSessionCoordinator` 管理观察者与目标的授权关系、提案、租约、派发与回执。通过窄命令/读取接口复用 `ConversationFacade.submit/perform`，避免 Facade 与协调器互相注入。`SessionPool` 的保活职责继续复用 `ConversationSessionManager`；目录查询、分叉和删除按职责下沉到 `ConversationCatalogService` 或等价边界。先画写入者与锁顺序，不能持有源会话写锁等待目标执行完成。

**MUST**：保留显式允许的 `DebugOperation` 参数、目标范围与上下文版本检查，不接受任意序列化消息、服务名、文件路径或授权对象。读许可和执行许可分离；被委派轮次不再提供跨会话诊断工具，不继承目标的工具许可。分叉不复制授权，撤销不复活旧卡，等待超时不自动重派。

```text
有效本机卡片或实际派发时仍有效的租约
  → 核对 observer / target / proposal / request / scope 与配额
  → 源消息 Answered(CONSUMED) 同步持久化成功
  → 至多一次派发至目标操作入口
  → 按实际受理或失败结果落回执；ACCEPTED 不是执行完成
```

| 中断点 | 验收条件 |
| --- | --- |
| 消费标记尚未提交或写失败 | 目标调用为零，不能再走旁路 |
| 标记已提交，尚未派发或结果不明 | 重启绝不重放；保留可诊断状态，不伪造成功 |
| 目标已受理，最终回执写失败 | 按请求身份核对或显示未知，不因掉线/超时再次执行 |
| 已过期、卡片重复、其他来源伪造、撤授权 | 拒绝并留下最小诊断，不把已存卡片重新注册为活提案 |

保持当前 15/30/60 分钟、最多 30 次、每分钟最多 6 次的约束；使用可控时钟覆盖边界。实际移交时复核租约身份、目标、有效期与 `debugScopeKey`，配置改变按现有范围失效。租约可跨内存会话回收，不跨进程重启。`LocalLeaseProposal` 必须本机批准或命中有效租约；普通 Web `/tool-approval`、ACP 和子代理不得越权。新鲜授权不代表旧提案有效。

## 3. 07B · 双速协议

基线单会话流先把整个会话转成 DTO 再决定 `node_update` 或 `snapshot`，`sequence` 为连接内计数。新协议的**提交版本**不由网络发送次数产生。优先使用 02 宿主的已确认变更与序列，先确定版本域和断线策略，再切发送端。

| 事件 | 最少语义 | 接收处理 |
| --- | --- | --- |
| `snapshot` | `protocolVersion`、会话身份/代次、`commitSeq`、已提交树、上下文和必要活动状态 | 初次连接、重连、无法增量时重建基准并清过期覆盖；若仍在生成，随后重发最新有效预览 |
| `message_preview` | 轮次、目标节点/消息、基准版本、预览次序和一个 `MessageDto` | 仅替换对应展示层，不推进提交序号、不写持久树。已过期、旧连接和旧轮次不得覆盖提交 |
| `node_commit` | `baseSeq → commitSeq`、变更的 `MessageNodeDto`、删除 ID、顺序/选中分支与头信息变化、基于同一基准的 `ContextPatch` | 校验基准后原子应用树和上下文，仅清理已被该提交覆盖的预览；无法无损表达则发全量快照 |

**MUST**：

- 快通道目标 40 ms 合并最新帧，不能每个 token 重建整棵 DTO 或重算 `ContextHistory`。慢通道与终态不经过该节流；定时器迟到不能使旧预览复活。单独覆盖首帧、静默末帧、无正文终态和仅活动状态变动。
- 版本在同一会话代次单调推进。若重建会话后不能保持序号连续，则换代并强制快照。不能假定观察最新状态就收到了每一次提交；慢客户端可合并为从真实基准计算的完整补丁，或退回快照。先订阅再取快照或等价原子机制，避免快照与首个事件间缺口。
- 前端忽略重复/过期提交；版本跳跃、错误 `baseSeq`、缺节点、跨代时停止套补丁并重取快照。页面切换和 SSE 关闭要取消计时器、断开旧订阅并释放引用。协议版本不一致触发受控刷新；缓存仍过旧时提示升级，不能无限刷新。
- 后端先提供可协商的兼容路径，再切 `web-ui`。旧包可降级到旧事件或可靠重载；不能指望旧包理解新字段。保留错误通知、心跳、目录失效和 01C 脱敏。双端稳定且回退验证完成后才删除 `ConversationDiff.kt` 和 02 兼容投影。

## 4. 07C · 类型导出（MAY）

先评估是否真的减少手写 DTO 漂移。选轻量现成工具或 `SerialDescriptor` 生成确定性 `web-ui/app/types/generated.ts`，以**公开传输 DTO** 为输入。覆盖 `UIMessagePart`、`ConversationDto`、`ContextStatus`、SSE 事件与已启用的 `ToolView`。验证 discriminator、`@SerialName`、可空/可缺省、默认值、ID、时间与数值精度，未知 Part 安全降级。禁止生成原始 Settings、凭据或内部授权类型。

若实施：明确生成命令与维护者；`./tools/fast-check.sh web` 保持无 Gradle、只读核对，可消费受版本控制的中间 schema。若 Kotlin 导出需 Gradle，放到独立集成/CI 任务比较 Kotlin 与中间产物；再比较产物与 TS。任一侧漂移都应失败，验收过程不能自动覆盖漂移。若暂缓，仍保留可执行的序列化样本对照。

## 5. 验收、回退与交接

### 真机验收选卡 · [执行规则与报告格式](acceptance.md)

- **07A 必验**：[E2E-AUTH-001](acceptance.md#e2e-auth-001) 对照本机 UI 和独立派发计数，复测 [E2E-MSG-001](acceptance.md#e2e-msg-001)、[E2E-CTX-003](acceptance.md#e2e-ctx-003)，确认授权后真实业务通路仍然可用。调试系统不能自证租约、防重放与拒绝远程审批，保留崩溃窗口和权限测试。
- **07B 必验**：[E2E-WEB-001](acceptance.md#e2e-web-001) 与 [E2E-RUN-001](acceptance.md#e2e-run-001) 对照。调试会话只记录目标状态，浏览器帧、重连、前端响应与版本回退另验。07C 只有生成器变化时不重复发模型请求。

### 独立检查与收口

- [ ] 07A：复用 `ChatDiagnosticsTest`、`DebugActionsTest`、`DebugSendRequestTest`，补齐三个崩溃窗口、授权过期/次数/速率、重复点击、scope 改变、远程拒绝与来源隔离。核对目标调用次数和源记录。
- [ ] 07B：模拟时钟、慢订阅、双客户端、掉线、预览与提交乱序、删除/切分支、版本跳跃与包不匹配。浏览器检查滚动、草稿、审批和上下文同步。固定长会话对比完整 DTO 转换次数、传输字节和预览延迟，不能只跑 typecheck。
- [ ] 07C 若启用，故意制造临时 schema 漂移验证门禁会失败，再还原并确认不改手写文件。核对 CI 也执行相同检查。

```bash
./tools/fast-check.sh app --tests '*ChatDiagnosticsTest' --tests '*DebugActionsTest' --tests '*DebugSendRequestTest'
./tools/fast-check.sh web
./tools/fast-check.sh pre-push --with-web
```

新增 SSE/前端行为用例按实际测试入口执行。逐项回退：TS 生成可退兼容类型，SSE 可退协商过的旧协议或快照，协调器只能回到保留 CONSUMED 屏障的命令路径；不得回退 01C 的脱敏。

### 最新交接

- 最近完成 / 提交：无。设计偏差与验证证据：尚无。
- 待确认：实际版本域、前端行为测试入口、07C 收益。
- 下一步：按现有调试测试列举所有派发路径和消费时机，先加故障注入再移动代码。
