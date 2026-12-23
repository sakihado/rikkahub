# Phase 02 · 展示投影、文档缓存与扁平时间线

[返回总纲](../ui-refactoring-plan.md) · 前置：[01 设计底座与表格引擎](phase-01-table-and-design-primitives.md) · 下游：[03 Project 空间与导航合流](phase-03-project-space-and-navigation.md)

**当前状态：进行中，首批为展示投影与文档缓存。** 本阶段彻底重构聊天消息的渲染管线：建立纯 Kotlin 展示投影层与页面级有界 `MarkdownDocument` 缓存，将 `ChatList` 从“一条完整 `MessageNode` 一个巨型列表项”升级为块级扁平时间线，并在 **节点 A** 完成性能与交互真机合验。

## 1. 范围与源码入口

- 时间线与滚动控制：`app/src/main/java/me/rerere/rikkahub/ui/pages/chat/{ChatList,ChatScrollAnchor,ChatListOverlays,ChatListPreview,ChatSelection,ConversationExport,ChatPage}.kt`。
- 消息与富文本管线：`app/src/main/java/me/rerere/rikkahub/ui/components/message/{ChatMessage,ChatMessageCot,ChatMessageTools,ChatMessageReasoning,MarkdownParagraphs,ContextControls}.kt`、`ui/components/richtext/{Markdown,MaterialMarkdown,SelectableContent}.kt`。
- 上游只读数据源：`service/{TurnPreview,ChatDiagnostics}.kt`、`data/ai/context/ContextHistory.kt`、BetterText `MarkdownDocument` / `MarkdownStreamParser`。

## 2. 核心设计契约（MUST）

1. **统一展示投影层（`TimelineProjection`）**：
   - 演进并收编现有 `groupMessageParts()`，接收 `ConversationDisplay` + `ContextHistory` + 展示配置，纯函数产出扁平 `TimelineItem` 列表与 `TimelineIndexMap`。
   - **自适应分块粒度**：普通短消息可保持紧凑单块以减少布局碎片；长助手回复按语义自然拆分为独立 `TimelineItem`（消息头、思考/工具链 `ThinkingBlock`、正文段落簇/大型独立 `Table` / `CodeBlock`、原生 `ChartBlock`、附件/译文、消息底栏与操作行），每个子项携带稳定复合 `key`（绑定 `nodeId + messageId + 块稳定标识`）与精细 `contentType`。
   - **聊天与长图导出同源**：`ConversationExport.kt` 的长图渲染直接消费同一套消息块投影模型（仅按导出选项过滤 `Notice / Reasoning` 并套用静态卡片外观），删除平行维护的消息拆块逻辑。
2. **页面级有界 `MarkdownDocument` 缓存**：
   - 直接对接 BetterText 的 `Markdown(document: MarkdownDocument, ...)` 渲染入口，打破“组件离屏即丢弃 AST、重入即在主线程同步重解析整段字符串”的耦合。
   - 对已提交（非流式）文本块，以内容与解析参数为键存入会话页面级有界 LRU 缓存（按总字符数封顶，例如 256K UTF-16 字符，随页面销毁自动释放）；流式生成中的末尾文本块单独走增量 `MarkdownStreamParser`，绝不污染或反复挤占历史块缓存。
3. **双侧缓存窗口与 `TimelineIndexMap` 精确导航**：
   - 为聊天 `LazyListState` 显式配置带前后保留区的 `LazyLayoutCacheWindow`（替代默认的 `behind = 0` 动态窗口），消除短距离反向回滑时的频繁销毁与冷测量尖峰。
   - 所有按消息定位的行为——进入会话初始滚动、发送新消息置顶锚点（`ChatScrollAnchor`）、上下条跳转（`MessageJumper`）、对话地图（`ChatListPreview`）点击跳转、多选（`ChatSelection`）——全部经 `TimelineIndexMap`（`nodeId / messageId ↔ 首尾 itemIndex`）换算；跨块正文选择保持合理的 `SelectableContent` 体验。
4. **页面级瞬态交互态（`ChatUiInteractionState`）与真实视口曝光**：
   - `ask_user` 未提交的草稿答案、用户手动展开/收起的思考链与工具详情开关统一保存在页面级 `ChatUiInteractionState`（按 `messageId / toolCallId` 索引），列表项离屏回收再滚回时状态 100% 保留。
   - 调试发送审批卡的 `onDebugSendCardShown` 必须绑定真实可见视口（`layoutInfo.visibleItemsInfo` 命中该项），严禁在 `LazyLayout` 离屏预组合/预测量阶段提前触发。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [ ] `ChatPage.kt`、`ChatScrollAnchor.kt`、`ChatListOverlays.kt`、`ChatListPreview.kt` 中零直接拿 `messageNodes.indexOf*` 结果裸调 `chatListState.*scrollToItem` 的残留（统一走 `TimelineIndexMap`）。
  - [ ] `ChatMessageTools.kt` 与 `ChainOfThought` 调用链中，`ask_user` 输入态与步骤展开态零无键局部 `remember { mutableState... }` 残留；`ConversationExport.kt` 删除重复的 `MessagePartBlock` 手工分发树。
- **定量单测与本地集成门禁**：
  - [x] **`TimelineProjectionTest`**：覆盖含多思考步、待审工具（强制露出）、8 张表格、代码块与流式尾部的复合消息；断言块序列、`key`、`contentType` 确定，且流式末尾追加文本时前序已封口块的投影对象与缓存命中保持稳定。
  - [x] **`TimelineIndexMapTest`**：断言多消息拆块与分支切换（`selectIndex` 变更）后，任意 `nodeId` 的首项/末项索引、锚点补白高度目标项与反查所属消息均精确无偏移。
  - [x] **`MarkdownDocumentCacheTest`**：断言字符权重淘汰上限生效、命中返回同一 `MarkdownDocument` 实例、流式与非流式隔离；无过滤 `./tools/fast-check.sh pre-push` 一次通过。
- **节点 A 真机调试验收**（按 [验收手册](acceptance-ui.md) 执行）：
  - [ ] 末次提交标记 `[apk]` 打包安装，跑通 [E2E-UI-PERF-001](acceptance-ui.md#e2e-ui-perf-001) 与 [E2E-UI-TIMELINE-001](acceptance-ui.md#e2e-ui-timeline-001)，回填 5～8 行量化验收摘要后方可切入 Phase 03。

### 最新交接

- Phase 02 进行中，首批交付 `TimelineProjection`、`TimelineIndexMap`、文档缓存与页面交互态。列表仍按节点挂载，未到节点 A。
- `project(display, history, cache, config, previous, streamParser)` 只投影选中分支；与聊天共用 `MessagePartBlock.kt` 的原始 part 索引、图表和待审露出规则。操作栏只接收 committed 节点。
- `ChatList` 按会话持有 256K UTF-16 LRU，`MaterialMarkdown` 走文档入口；流式尾部独立解析。扁平化时用 `projection.document(item, cache)` 取块，勿重复解析整段；首投影放后台，续帧传上一帧和同一回复的解析器。
- `ChatUiInteractionState` 按消息/工具隔离草稿和展开态；调试审批须列表键命中且控件可见。切列表时把 `DebugCardExposure` 的 `itemKey` 从节点 ID 改为思考块复合键。
- 新增 4 组 18 项回归已纳入 `tools/app-core-tests.txt`；无过滤 `./tools/fast-check.sh pre-push` 通过（AI 343、App 484，零失败、零跳过）。
- 下一批同步切扁平 `ChatList`、双侧窗口、`TimelineIndexMap` 导航/锚点/多选、跨块选择与长图导出同源；清掉裸消息下标滚动和导出分发树后再勾静态门禁。
- 阶段收口再打包跑节点 A 两项真机合验，不跨入 Phase 03。
