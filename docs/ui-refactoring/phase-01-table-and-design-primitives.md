# Phase 01 · 设计底座与单阶段表格引擎

[返回总纲](../ui-refactoring-plan.md) · 下游：[02 展示投影与扁平时间线](phase-02-timeline-and-markdown-pipeline.md)

**当前状态：已完成（本地三道门禁已过，免独立打包，与 Phase 02 合入节点 A 真机验收）。** 本阶段在不改动聊天列表外层结构的前提下，先拔除实测占比 76%～92% 的表格双倍子组合热点，并把全仓重复的基础 UI 原语一次性收口，建立后续四个阶段共用的轻量设计底座。

## 1. 范围与源码入口

- 表格与富文本：`ui/src/main/java/me/rerere/ui/table/DataTable.kt`、`ui/src/main/java/me/rerere/ui/charts/ChartTable.kt`、`ui/src/main/java/me/rerere/ui/diagnostics/RenderDiagnostics.kt`、`app/src/main/java/me/rerere/rikkahub/ui/components/richtext/{MaterialMarkdown,Markdown,HighlightCodeBlock}.kt`。
- 基础控件与分组原语：`ui/src/main/java/me/rerere/ui/components/{Switch,Form,Input,ToggleSurface}.kt`、`app/src/main/java/me/rerere/rikkahub/ui/components/ui/CardGroup.kt`、`app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingMcpDetailPage.kt`。

## 2. 核心设计契约（MUST）

1. **单次子组合表格布局（消除 `2 × N` 槽位膨胀）**：
   - 废除 `DataTable` 中第一轮 `"h1_$c" / "b1_${r}_$c"` 测自然宽高、第二轮再新建 `"h2_$c" / "b2_${r}_$c"` 测固定列宽与行高的双套 `SubcomposeLayout` 写法。
   - **将单元格内容测量与背景/边框修饰解耦**：每个单元格内容（无论是 Markdown `MarkdownInlineContent` 还是 `ChartTable` 的图例组合块）在同一布局周期内**只组合一次**；在确定每列目标宽度（含 `columnMinWidths`、`columnMaxWidths` 及 `stretchToFillWidth` 比例拉伸）后测量单元格内容得到真实行高，背景底色、斑马纹与网格分隔线直接在布局/绘制阶段按计算好的行列几何矩形统一绘制，不再为画统一行高边框而二次子组合单元格。
   - 注意 Compose Lookahead 下同一 `Measurable` 不可非法二次 `measure` 的约束：列宽估算优先基于 `IntrinsicMeasurable`（`maxIntrinsicWidth`）或单次受限测量完成，确保普通布局与 `animateContentSize` / Lookahead 作用域下均零崩溃。
   - 完整保留横向滚动、列对齐/单元格对齐覆盖、内联公式/代码/链接点击选择，以及 `TableCard` 的源码复制与 CSV 导出能力。
2. **渲染诊断可观测性连续**：
   - 保持 `RenderDiagnostics` 与 `GlobalDiagnosticsTest` 正常工作；表格测量耗时继续向 `RenderDiagnostics` 上报（单阶段实现可只记实际发生的测量阶段或将固定回填阶段记零/合并，确保 `debug_render` 能直接对比改造前后的单表总耗时与单元格规模）。
3. **基础设计原语收口与触达清扫**：
   - 物理删除 `ui/src/main/java/me/rerere/ui/components/Switch.kt`，将 `SettingMcpDetailPage.kt` 等残留调用全部迁至 MD3 `Switch` 或 `CardGroup.switchItem`。
   - 提供统一的紧凑图标操作按钮原语（规整点击水波纹、无障碍语义与最小触控热区），替换 `TableCard`、`HighlightCodeBlock` 等工具栏中裸写的 `Icon + Modifier.onClick + size(16.dp)`。
   - 对本阶段触达文件执行总纲第 3 节「触达即清扫」（去除 `TableCard` 多余硬边框叠加等）。

## 3. 刚性验收门禁

- **结构与静态门禁**：
  - [x] `rg 'h2_|b2_' ui/src/main/java/me/rerere/ui/table/DataTable.kt` 匹配数为 `0`；文件 `ui/src/main/java/me/rerere/ui/components/Switch.kt` 已物理删除，`rg 'me\.rerere\.ui\.components\.Switch' app/ ui/` 匹配数为 `0`。
  - [x] `TableCard` 与 `HighlightCodeBlock` 顶部操作栏零裸 `Icon + Modifier.onClick` 写法。
- **定量单测与本地集成门禁**：
  - [x] 新增表格列宽与行高纯算法单测（覆盖窄表 `stretchToFillWidth` 比例拉伸、超宽列 `maxWidth` 截断与对齐、空行/不等长行列边界），断言计算结果确定且无越界。
  - [x] `GlobalDiagnosticsTest` 保持全绿；无过滤 `./tools/fast-check.sh pre-push` 一次通过。
- **里程碑真机验收**：本阶段免独立打包，与 Phase 02 合并进入 **节点 A**（由 `E2E-UI-PERF-001` 验证单表测量耗时跳水）。

### 最新交接

- **状态**：Phase 01 及独立审查 P1/P2/P3 修复已全部落地并验证通过（免独立打包，并入 Phase 02 节点 A 真机合验）。
- **核心设计取舍**：
  - `DataTable` 改为单次组合 `Layout(contents = ...)` + `MultiContentMeasurePolicy` + `drawBehind` 绘制底色/斑马纹/内部网格线（`Snapshot.withoutReadObservation` 隔离写回，兼容 Lookahead 与 LTR/RTL）；常规单元格由 `maxIntrinsicWidth` 估宽后单次受限 `measure`。
  - **P1 兼容**：`MathBlock` 改用 BetterText 公开 `rememberLatexLayout(displayMode=true) + Latex + horizontalScroll` + 无 `SubcomposeLayout` 的 `Layout`，保留公式居中/`\tag` 右对齐/横向滚动且支持 intrinsic；`DataTable` 对任意第三方 `SubcomposeLayout` 单元格仅识别 Compose `NoIntrinsicsMeasurePolicy` 的特定 `IllegalStateException`，执行单次有限宽预测量并复用 `Placeable`（无关异常原样上抛，绝不二次 `measure`）。
  - **P2 触控与无障碍**：`CompactIconButton` 保留 32dp 视觉容器与按压形变，默认遵循 `LocalMinimumInteractiveComponentSize`（48dp 触控热区）并强制非空 `contentDescription`；`McpToolCard` 消除嵌套可点击无标签按钮。
  - **P3 边界闭环**：`DataTableLayout` 将单列宽度收敛至 Compose 18-bit `Constraints` 上限 `262_142`，`tableWidth`/`tableHeight` 采用饱和 `Long` 求和并收敛至 `16_777_215`。
- **节点 A 诊断口径（重要）**：旧版 `TABLE_NATURAL`/`TABLE_FIXED` 含 2× 单元格子组合耗时，新版单次组合已迁回 Compose 组合期，这两个 span 仅反映布局阶段耗时，不可直接与旧版 span 做 1:1 绝对值对账；**节点 A 端到端可比主指标应以 `RenderFrame` 整帧指标（`ms` / `p95Ms` / `p99Ms` / `slowFrames` 及 `animationMs + layoutMs`）为准**，span 仅作布局子阶段拆解与离屏重入零重解析观测。
- **验证**：静态门禁全过；`DataTableLayoutTest`（10/10）、`DataTableMeasurePolicyTest`（6/6）、`MarkdownTableMathRegressionTest`（2/2，真实 BetterText 解析器）、`GlobalDiagnosticsTest`（2/2）与无过滤 `./tools/fast-check.sh pre-push` 全部通过。
- **下一步**：新会话按 `docs/ui-refactoring-plan.md` 入口启动 Phase 02。
