# Phase 02 · 展示投影、文档缓存与扁平时间线

[返回总纲](../ui-refactoring-plan.md) · 前置：[01 设计底座与表格引擎](phase-01-table-and-design-primitives.md) · 下游：[03 Project 空间与导航合流](phase-03-project-space-and-navigation.md)

**当前状态：已完成，节点 A 已由维护者签收。** 本阶段建立纯 Kotlin 展示投影层与页面级有界 `MarkdownDocument` 缓存，将 `ChatList` 从“一条完整 `MessageNode` 一个巨型列表项”升级为块级扁平时间线。真机实测与本次豁免范围见「最新交接」。

## 1. 范围与源码入口

- 时间线与滚动控制：`app/src/main/java/me/rerere/rikkahub/ui/pages/chat/{ChatTimeline,TimelineProjection,TimelineIndexMap,ChatList,ChatScrollAnchor,ChatListOverlays,ChatListPreview,ChatSelection,ConversationExport,ChatPage}.kt`。
- 消息与富文本管线：`app/src/main/java/me/rerere/rikkahub/ui/components/message/{ChatMessage,ChatMessageCot,ChatMessageTools,ChatMessageReasoning,MessagePartBlock,ChatUiInteractionState,ContextControls}.kt`、`ui/components/richtext/{Markdown,MaterialMarkdown,SelectableContent}.kt`。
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
   - 为聊天 `LazyColumn` 显式配置带前后保留区的 `LazyLayoutCacheWindow`（替代默认的 `behind = 0` 动态窗口），消除短距离反向回滑时的频繁销毁与冷测量尖峰。
   - 所有按消息定位的行为——进入会话初始滚动、发送新消息置顶锚点（`ChatScrollAnchor`）、上下条跳转（`MessageJumper`）、对话地图（`ChatListPreview`）点击跳转、多选（`ChatSelection`）——全部经 `TimelineIndexMap`（`nodeId / messageId ↔ 首尾 itemIndex`）换算；跨块正文选择保持合理的 `SelectableContent` 体验。
4. **页面级瞬态交互态（`ChatUiInteractionState`）与真实视口曝光**：
   - `ask_user` 未提交的草稿答案、用户手动展开/收起的思考链与工具详情开关统一保存在页面级 `ChatUiInteractionState`（按 `messageId / 原始 partIndex / toolCallId` 索引），列表项离屏回收再滚回时状态 100% 保留。
   - 调试发送审批卡的 `onDebugSendCardShown` 必须绑定真实可见视口（`layoutInfo.visibleItemsInfo` 命中该项），严禁在 `LazyLayout` 离屏预组合/预测量阶段提前触发。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [x] `ChatPage.kt`、`ChatScrollAnchor.kt`、`ChatListOverlays.kt`、`ChatListPreview.kt` 中零直接拿 `messageNodes.indexOf*` 结果裸调 `chatListState.*scrollToItem` 的残留（统一走 `TimelineIndexMap`）。
  - [x] `ChatMessageTools.kt` 与 `ChainOfThought` 调用链中，`ask_user` 输入态与步骤展开态零无键局部 `remember { mutableState... }` 残留；`ConversationExport.kt` 删除重复的 `MessagePartBlock` 手工分发树。
- **定量单测与本地集成门禁**：
  - [x] **`TimelineProjectionTest`**：覆盖含多思考步、待审工具（强制露出）、8 张表格、代码块与流式尾部的复合消息；断言块序列、`key`、`contentType` 确定，且流式末尾追加文本时前序已封口块的投影对象与缓存命中保持稳定。
  - [x] **`TimelineIndexMapTest`**：断言多消息拆块与分支切换（`selectIndex` 变更）后，任意 `nodeId` 的首项/末项索引、锚点补白高度目标项与反查所属消息均精确无偏移。
  - [x] **`MarkdownDocumentCacheTest`**：断言字符权重淘汰上限生效、命中返回同一 `MarkdownDocument` 实例、流式与非流式隔离；无过滤 `./tools/fast-check.sh pre-push` 一次通过。
- **节点 A 真机调试验收**（按 [验收手册](acceptance-ui.md) 执行）：
  - [x] 节点 A 签收（2026-12-24）：`[apk]` 候选已安装，量化摘要已回填。维护者基于实际使用体验批准本次验收通过，豁免 [E2E-UI-PERF-001](acceptance-ui.md#e2e-ui-perf-001) 与 [E2E-UI-TIMELINE-001](acceptance-ui.md#e2e-ui-timeline-001) 的剩余验证，不代表两卡逐项实测通过。

### 最新交接

- Phase 02 已接入生产 `ChatList` 与长图同源 `TimelineBlock`；会话后台串行投影、双侧各 0.75 屏、共享选择容器；导航、锚点、分支与多选统一经 `TimelineIndexMap`。
- 历史 LRU 256K UTF-16，超额文档独立单槽上限 1M，更大由在挂片段共享；解析在页锁外。译文无终态信号，不入历史缓存。工具交互键含消息、原始 part 位置和调用 ID。
- PASS 静态、资源、无过滤 `pre-push`（AI 343 + App 503，零失败、零跳过），含同消息重复/空 ID、锁竞争、跨段公式和导出过滤。
- PASS JVM 反例：超额文档 20 项往返全量解析 1 次；两篇各超 1M 的活跃文档交替读取 72 次，挂载后新增解析 0 次，热历史实例未变。
- PASS 同文夹具（非帧数据）：12,601 UTF-16、8 表 192 格、1 代码块，USER 1 项、ASSISTANT 20 项；原 USER 基线保留。
- PASS 构建：`c82572d1` / Release `51480658983`，ARM64 未签名 APK 已导出；后续仅改 CI、测试和文档，未改生产代码。
- PASS Android 15 模拟器：`ac858928` / `compose` `51503878770`，XML 5/5，零跳过。实测助手分块与多选、分支定位、草稿恢复、累计译文隔离、表格离屏后短距回滑原位且工具栏节点 ID 不变。
- 节点 A 真机（2026-12-24，Asia/Shanghai）：维护者确认安装 `c82572d1` / `51480658983` 候选，三轮均反馈流畅。两条授权合成会话已有历史；分页回读同文行标版，各单文本 12,601 UTF-16、8 表 192 格、1 代码块，非旧基线原文。
- USER 17:25:55–17:26:20：2,481 帧，P99 9.702 ms，最大 17.256 ms，>33 ms 0、丢报 0；扩至 17:26:25 共 2,653 帧，P99 9.921 ms，>33 ms 1（35.992 ms）、丢报 0。
- USER 窗前 17:25:50 首显帧 62.367 ms（绘制 56.781 ms）；首轮 8 表计时 3.484 + 0.392 = 3.876 ms，单表最大 0.735 ms。滚动时索引 31 出现两个不同 MESSAGE 实例（12.113 / 9.683 ms），返程距离未定。
- ASSISTANT（帧数 / P99 / 最大，ms）：17:30:05–17:30:35 为 2,398 / 11.481 / 27.391（组件已覆盖）；补测进场 17:46:41–17:46:42.250 为 129 / 8.379 / 31.915（滚动前无表计时），按反馈起点 17:46:50–17:47:03 为 1,250 / 9.689 / 29.488；各窗 >33 ms 0、丢报 0。
- 补测按滚动事件另取 17:46:42.250–17:46:57（与反馈窗重叠，不累加）：1,603 帧，P99 9.905 ms，最大 15.527 ms，超设备期限 1、>33 ms 0、丢报 0。8 张 24 格表依次对应索引 63→49（步长 −2），返程反序；MESSAGE / MARKDOWN / 单表单轮峰值分别 3.750 / 3.737 / 1.529 ms。
- INCONCLUSIVE `E2E-UI-PERF-001`：返程索引 57 在 17:46:52.700 和 17:46:54.160 出现两个不同实例（2.908 / 2.701 ms）；两次已发布视口均为 55–56，不能判定是否可见后短距重挂。本次免补受控短折返与旧版同角色同文对照，实际遇到性能问题再排查。
- PASS `E2E-MSG-001`：仅新增 1 个用户节点，编辑出 B 后切回 A，两分支保留且仅 A 选中；三次均完成并落盘，未生成回复。两会话空闲、无待审、队列空且未暂停，保留夹具。
- `E2E-UI-TIMELINE-001` 未逐项实测：短问答 `E2E-RUN-001`、置顶跟随、导航与分支、跨块复制、多选与长图、思考与草稿、审批曝光及译文的真机合验获本次豁免。维护者确认实际使用无明显问题，节点 A 验收通过，Phase 02 收口。
