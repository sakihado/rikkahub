# Phase 05 · 双速 Web SSE

[返回总纲](../architecture-refactoring-plan.md) · 前置：[01C Web 脱敏](phase-01-safety-persistence.md)、[02 双速会话与门面](phase-02-turn-engine.md) · 下游：[06 ACP 接入](phase-06-acp-backend.md)

**当前批次：05A · 等待前置完成。** 本阶段将 Phase 02 已分离的 `preview / committed` 双速状态接通至单会话 Web SSE（`/api/conversations/{id}/stream`）与 `web-ui`，消除每个流式 token 全量转换整棵会话 DTO 的开销，并采用**“序号不连续即回退全量 `snapshot`”**的极简一致性协议。

## 1. 范围与源码入口

- `:app` Web 层：`app/src/main/java/me/rerere/rikkahub/web/` 下 `WebApiModule.kt`、`routes/{ConversationRoutes,EventsRoutes,ConversationDiff}.kt`、`dto/WebDto.kt` 及 Phase 02 的 `ConversationFacade` / `ConversationSession`。
- `web-ui` 前端（先读 `web-ui/AGENTS.md`）：`web-ui/app/services/{api,events}.ts`、`routes/conversations.tsx`、`stores/`、`types/{dto,parts,conversation,settings}.ts`。
- **边界约束**：全局 `/api/events` 继续严格遵守 01C 的最小白名单脱敏合同；不重写 Web UI 组件库，不造服务端历史补丁缓存队列，不做 Kotlin→TS 代码生成器。Ktor 嵌入静态产物与 `web-ui` 同仓同步更新切换。

## 2. 核心正向契约（MUST）

单会话流 `/api/conversations/{id}/stream` 仅定义三类事件，共享 `ConversationSession` 的同源单调递增提交序号 `commitSeq` 与会话代次 `incarnation`：

| 事件类型 | 发送时机与载荷 | 前端归约与回退规则 |
| --- | --- | --- |
| `snapshot` | 初次建连、重连或复杂结构变动；含 `incarnation`、`commitSeq`、完整已提交 `ConversationDto`（含上下文状态）及当前活跃 `preview`（若有） | 直接整份替换前端会话基准，并清理陈旧的本地预览覆盖层 |
| `message_preview` | `preview` 流式变化时约 **40 ms 节流**合并最新帧；仅含 `incarnation`、`turnId`、目标节点/消息 ID、基准 `commitSeq` 与单个流式 `MessageDto` | 仅更新前端对应消息的瞬态展示层，**不推进 `commitSeq`**；服务端不转换未变更的历史节点 |
| `node_commit` | 每次 `saveDelta` 提交成功即发（**不经过 40 ms 节流**）；含 `incarnation`、`prevCommitSeq → commitSeq` 及本次变更/移除的节点与会话头摘要 | **仅当前端本地 `commitSeq == prevCommitSeq` 且同代次时**增量合并，并清除已被该提交覆盖的 `preview` |

- **不连续即回退全量 `snapshot`（严禁差量追赶）**：前端一旦发现 `prevCommitSeq != localCommitSeq`（慢客户端漏帧、序号跳跃）、`incarnation` 变化、找不到目标节点或 SSE 断线重连，**立即丢弃该增量帧并重新请求/回退全量 `snapshot`**；服务端对整树替换、分叉或恢复亦可直接下发 `snapshot`。
- **防覆盖与资源释放**：40 ms 节流定时器的迟到预览帧不得覆盖已推进 `commitSeq` 的终态或 checkpoint 结果；客户端断开 SSE 或切走会话时必须立即取消节流协程/定时器并释放会话引用计数。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [ ] 服务端与 `web-ui` 均无多步历史 diff 缓存队列或复杂 `ContextPatch` 重算状态机；全局 `/api/events` 的 01C 伪密钥哨兵测试继续通过。
- **定量单测断言与本地集成门禁**：
  - [ ] **流式零整树转换断言**：单轮连续产生 30 个流式 chunk 期间，服务端全量 `ConversationDto` 转换次数 `== 0`（仅发射节流后的单消息 `message_preview`），且终态 `node_commit` 发出后迟到的节流帧不会回退或覆盖已提交消息。
  - [ ] **连续合并与跳跃回退断言**：`prevCommitSeq` 连续递增时前端增量应用结果与全量 `snapshot` 深度相等；人为注入序号跳跃（如 `1 → 3`）或 `incarnation` 变更时，前端 `100%` 丢弃增量帧并触发全量 `snapshot` 同步，无残留旧预览。
  - [ ] **断连回收断言**：SSE 连接关闭后，关联的节流任务取消且会话池引用计数准确递减归零；`./tools/fast-check.sh web` 与 `./tools/fast-check.sh pre-push --with-web` 全绿。
- **里程碑真机验收**：本阶段免独立打包，与 Phase 06 合并进入 **节点 4 真机调试验收**（跑 [E2E-WEB-001](acceptance.md#e2e-web-001)）。

### 最新交接

- **当前状态**：未开始，等待前置阶段完成。
- **范围裁定**：仅聚焦单会话双速 SSE（40ms 单消息预览 + `commitSeq` 不连续即回退 `snapshot`）；原 `07A` 已前移至 Phase 02，原 `07C` 类型生成器按总纲 Out of Scope 不做。
- **下一步**：对接 Phase 02 `ConversationFacade` 暴露的 `committed/preview` 流与提交序号，先实现服务端三事件流与序号跳跃/断连回收单测。
