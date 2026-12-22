# Phase 07 · 跨会话协调、双速 SSE 与类型一致性

[返回总纲与阶段状态](../architecture-refactoring-plan.md) · 前置：[01C](phase-01-safety-persistence.md)、[02](phase-02-turn-engine.md)、[03A/B](phase-03-tool-workspace-runtime.md) · 不依赖 06

**当前批次：07A · 等待前置验收。** 07A 仅做跨会话诊断协调职责平移并原样保留现有 `CONSUMED` 写前屏障（不新增崩溃恢复机制）；07B 双速 SSE 采用“快通道预览 + 提交序号不连续即回退全量 `snapshot`”的简单策略；07C 为按需选做（MAY）。

## 1. 范围与源码入口

目标：从 `ChatService` 移出跨会话调度，用已分离的会话状态减少每个 chunk 的跨端工作。**不做**新的远程控制能力、扩大租约范围、重写 Web UI、重建第二个会话池或为生成 TS 暴露内部模型。

- 读 `docs/conversation-debugging.md`。App `service/` 的 `ChatService.kt`、`ChatDiagnostics.kt`、`ContinuousDebug.kt`、`DebugActions.kt`、`DebugApproval.kt`、`DebugRead.kt`、`DiagnosticJournal.kt`、`ConversationAction.kt`、`ConversationSessionManager.kt` 和 02 的实际门面。检查 `dispatchDebugRequest`、提案注册、`debugScopeKey`、配额扣减与目标回执。
- `app/src/main/java/me/rerere/rikkahub/web/` 的 `WebApiModule.kt`、`routes/{ConversationRoutes,EventsRoutes,ConversationDiff}.kt`、`dto/WebDto.kt`。区分全局 `/api/events` 与单会话 `/api/conversations/{id}/stream`。前者保持 01C 的脱敏合同。
- 读 `web-ui/AGENTS.md` 后核对 `web-ui/app/services/{api,events}.ts`、`routes/conversations.tsx`、`stores/`、`types/{dto,parts,conversation,settings}.ts`、`components/message/` 与 `web-ui/package.json`。历史说明和路由不一致时以真实注册点为准。

## 2. 07A · 诊断协调职责平移（保留现有 `CONSUMED` 屏障，不新增崩溃恢复）

**职责平移（SHOULD）**：将观察者与目标之间的授权、提案、连续租约、派发与回执协调逻辑从 `ChatService` 平移至 `CrossSessionCoordinator`，通过 `ConversationFacade` 窄接口调用目标会话，避免互相循环依赖，且不持有源会话写锁等待目标执行完成。`ConversationSessionManager` 继续负责会话池保活。

**保留既有安全屏障，不造新恢复机制（MUST）**：

- **仅平移职责，不新增任何崩溃恢复状态机、独立派发持久化日志或重启对账机制**。原样保留现有 `Answered(CONSUMED)` 同步写前屏障（标记写失败则零派发；标记落盘后进程崩溃或中断绝不重放，按既有行为视为已消费/结果未知即可）。
- 原样保留显式允许的 `DebugOperation`、目标范围与版本校验、读/执行许可分离、分叉不继承授权、连续租约配额（15/30/60 分钟、至多 30 次、每分钟 6 次，仅内存有效不跨重启）以及仅限本机批准（拒绝普通 Web `/tool-approval`、ACP 与子代理越权）的全部现有约束。

```text
有效本机卡片或仍有效的内存租约
  → 核对 observer / target / proposal / scope 与配额
  → 沿用既有源消息 Answered(CONSUMED) 同步落盘屏障
  → 至多一次派发至目标操作入口并回填受理回执（中断绝不自动重放）
```

## 3. 07B · 双速 SSE（快通道预览 + 序号不连续即回退全量 `snapshot`）

**核心简化策略（MUST）**：利用 02 已分离的 `preview` 与 `committed` 状态，采用**「快通道节流推送单消息预览 + 慢通道推送单步提交，提交序号一旦不连续即直接回退全量 `snapshot`」**的极简协议，**不做慢客户端跨多步补丁合并、复杂 `ContextPatch` 差量重算或多协议长期协商状态机**：

| 事件 | 极简语义 | 接收与回退处理 |
| --- | --- | --- |
| `snapshot` | 会话代次、`commitSeq`、完整已提交会话 DTO（含上下文状态）与当前活跃预览（若有） | 初次连接、重连或增量序号不连续时直接整份替换本地基准，并清理陈旧预览覆盖层 |
| `message_preview` | 当前轮次、目标节点/消息 ID、基准 `commitSeq` 与单个流式 `MessageDto` | 约 40 ms 节流合并最新帧，仅替换前端对应消息的展示覆盖层，不推进 `commitSeq`，不每个 token 转换整棵会话树 |
| `node_commit` | `prevCommitSeq → commitSeq`（单步递增）及本次变更的节点/头摘要 | **仅当前端本地 `commitSeq == prevCommitSeq` 且同代次时应用**并清除已被覆盖的预览；复杂结构变动服务端可直接发 `snapshot` |

- **不连续即回退全量 `snapshot`**：前端若发现 `prevCommitSeq` 与本地当前 `commitSeq` 不一致（慢客户端漏帧、序号跳跃、跨会话代次、缺目标节点）或断线重连，**立即丢弃增量帧并重新拉取/回退全量 `snapshot`**，严禁在服务端或前端维护复杂的历史变更日志做差量追赶。
- 慢通道与终态提交不经过 40 ms 预览节流，定时器迟到帧不得覆盖已推进 `commitSeq` 的提交结果。SSE 断开与切页必须取消定时器并释放会话引用；全局 `/api/events` 继续保持 01C 的最小白名单脱敏。Web 前端与 Ktor 嵌入静态产物在同仓同步更新切换即可。

## 4. 07C · 类型导出（MAY）

先评估是否真的减少手写 DTO 漂移。选轻量现成工具或 `SerialDescriptor` 生成确定性 `web-ui/app/types/generated.ts`，以**公开传输 DTO** 为输入。覆盖 `UIMessagePart`、`ConversationDto`、`ContextStatus`、SSE 事件与已启用的 `ToolView`。验证 discriminator、`@SerialName`、可空/可缺省、默认值、ID、时间与数值精度，未知 Part 安全降级。禁止生成原始 Settings、凭据或内部授权类型。

若实施：明确生成命令与维护者；`./tools/fast-check.sh web` 保持无 Gradle、只读核对，可消费受版本控制的中间 schema。若 Kotlin 导出需 Gradle，放到独立集成/CI 任务比较 Kotlin 与中间产物；再比较产物与 TS。任一侧漂移都应失败，验收过程不能自动覆盖漂移。若暂缓，仍保留可执行的序列化样本对照。

## 5. 验收、回退与交接

### 阶段收口真机抽检 · [抽检手册](acceptance.md)

- **中间子批次免真机门禁**：07A 职责平移与 07B 双速 SSE 开发期间通过本地 `fast-check`（含 `--with-web`）推进。
- **Phase 07 收口抽检**：阶段收口时抽跑 [E2E-WEB-001](acceptance.md#e2e-web-001)（浏览器流式预览与断线重连回退全量 `snapshot` 后双端一致）及 [E2E-AUTH-001](acceptance.md#e2e-auth-001)（确认协调器平移后授权与拒绝行为正常）1～2 张核心卡即可。

### 独立检查与收口

- [ ] 07A：平移后既有 `ChatDiagnosticsTest`、`DebugActionsTest`、`DebugSendRequestTest` 全部通过，`CONSUMED` 写前屏障、配额与拒绝远程审批语义无退化，且未新增崩溃恢复机制。
- [ ] 07B：流式 chunk 仅走 `message_preview`（不每帧全量转换会话 DTO）；`commitSeq` 连续时正常增量更新，序号跳跃/不连续或重连时前端可靠回退全量 `snapshot`，且不残留过期预览。
- [ ] 07C（若按需启用）：只读类型校验接入 `./tools/fast-check.sh web` 且不导出任何敏感设置字段。

```bash
./tools/fast-check.sh app --tests '*ChatDiagnosticsTest' --tests '*DebugActionsTest' --tests '*DebugSendRequestTest'
./tools/fast-check.sh web
./tools/fast-check.sh pre-push --with-web
```

回退时双速 SSE 可直接退回全量 `snapshot` 推送，协调器退回原入口但必须保留 `CONSUMED` 屏障与 01C Web 脱敏。

### 最新交接

- 最近完成 / 提交：无。
- 范围裁定：07A 仅做职责平移并保留现有 `CONSUMED` 屏障（不新增崩溃恢复机制）；07B 采用“快通道预览 + 提交序号不连续即回退全量 `snapshot`”极简策略；07C 按需选做。
- 下一步：盘点 `ChatService` 现有诊断派发调用点，在保持现有诊断测试与 `CONSUMED` 屏障不变的前提下直接平移至 `CrossSessionCoordinator`。
