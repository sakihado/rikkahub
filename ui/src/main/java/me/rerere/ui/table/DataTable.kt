@file:Suppress("unused")

package me.rerere.ui.table

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MultiContentMeasurePolicy
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isFinite
import androidx.compose.ui.unit.isSpecified
import me.rerere.ui.diagnostics.RenderDiagnostics
import me.rerere.ui.diagnostics.RenderPart
import me.rerere.ui.diagnostics.RenderRecording

private val EmptyCellContent: @Composable () -> Unit = {}

/**
 * DataTable（单次组合自定义布局 + 横向滚动 + 行内等高）
 * - 每个单元格在同一布局周期内只组合并测量一次，避免双阶段子组合膨胀与 Lookahead 重复测量异常
 * - 常规单元格由 `maxIntrinsicWidth` 估算列宽后单次受限测量；若第三方/自定义单元格内含 `SubcomposeLayout`
 *   （不支持 intrinsic 查询），则仅对该单元格执行一次有限宽预测量并复用结果，绝不二次测量或吞掉无关异常
 * - 单元格背景、斑马纹与内部网格线统一在绘制阶段渲染；`TABLE_NATURAL` / `TABLE_FIXED` 仅统计布局阶段耗时，
 *   不再包含单元格组合期耗时（组合成本归入 Compose 常规组合阶段，端到端对比需看 `RenderFrame` 整帧指标）
 */
@Composable
fun DataTable(
    headers: List<@Composable () -> Unit>,
    rows: List<List<@Composable () -> Unit>>,
    modifier: Modifier = Modifier,
    cellPadding: Dp = 4.dp,
    cellBorder: BorderStroke? = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    headerBackground: Color = MaterialTheme.colorScheme.surfaceVariant,
    zebraStriping: Boolean = false,
    columnMinWidths: List<Dp> = emptyList(),
    columnMaxWidths: List<Dp> = emptyList(),
    cellAlignment: Alignment = Alignment.CenterStart,
    // 按列覆盖 cellAlignment，缺省的列沿用 cellAlignment
    columnAlignments: List<Alignment> = emptyList(),
    // 按单元格覆盖所在列的对齐方式，row 是 rows 的下标；返回 null 时沿用列的对齐方式
    bodyCellAlignment: ((row: Int, column: Int) -> Alignment?)? = null,
    outerBorder: BorderStroke? = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    shape: Shape = MaterialTheme.shapes.small,
    stretchToFillWidth: Boolean = true,
) {
    val columnCount = resolveTableColumnCount(headers.size, rows.map { it.size })
    if (columnCount == 0) {
        Box(modifier = modifier)
        return
    }

    val rowCount = rows.size
    val hasHeader = headers.isNotEmpty()
    val totalCells = columnCount * (rowCount + if (hasHeader) 1 else 0)
    val recording = RenderDiagnostics.active
    val instance = if (recording == null) 0 else remember(recording) { recording.nextInstance() }
    val hScroll = rememberScrollState()
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer

    val cellContents = remember(headers, rows, columnCount, hasHeader) {
        buildList(totalCells) {
            if (hasHeader) {
                for (c in 0 until columnCount) {
                    add(headers.getOrNull(c) ?: EmptyCellContent)
                }
            }
            for (r in 0 until rowCount) {
                val row = rows[r]
                for (c in 0 until columnCount) {
                    add(row.getOrNull(c) ?: EmptyCellContent)
                }
            }
        }
    }

    val geometryState = remember { mutableStateOf<TableLayoutGeometry?>(null) }

    BoxWithConstraints(
        modifier = modifier
            .clip(shape)
            .then(
                if (outerBorder != null) Modifier.border(outerBorder, shape) else Modifier
            )
    ) {
        // 捕获滚动视口的可用宽度，用于在内容较窄时把列宽拉伸铺满
        val viewportMaxWidth = constraints.maxWidth

        val measurePolicy = remember(
            columnCount,
            rowCount,
            hasHeader,
            viewportMaxWidth,
            cellPadding,
            columnMinWidths,
            columnMaxWidths,
            cellAlignment,
            columnAlignments,
            bodyCellAlignment,
            stretchToFillWidth,
            recording,
            instance,
        ) {
            createDataTableMeasurePolicy(
                columnCount = columnCount,
                rowCount = rowCount,
                hasHeader = hasHeader,
                viewportMaxWidth = viewportMaxWidth,
                cellPadding = cellPadding,
                columnMinWidths = columnMinWidths,
                columnMaxWidths = columnMaxWidths,
                cellAlignment = cellAlignment,
                columnAlignments = columnAlignments,
                bodyCellAlignment = bodyCellAlignment,
                stretchToFillWidth = stretchToFillWidth,
                recording = recording,
                instance = instance,
                onGeometryMeasured = { geometry ->
                    val previous = Snapshot.withoutReadObservation { geometryState.value }
                    if (previous != geometry) {
                        geometryState.value = geometry
                    }
                },
            )
        }

        Box(modifier = Modifier.horizontalScroll(hScroll)) {
            Layout(
                contents = cellContents,
                modifier = Modifier.drawBehind {
                    val geometry = geometryState.value ?: return@drawBehind
                    val widthF = size.width
                    val heightF = size.height

                    // 表头底色
                    if (geometry.headerHeight > 0 && headerBackground != Color.Transparent) {
                        drawRect(
                            color = headerBackground,
                            topLeft = Offset.Zero,
                            size = Size(widthF, geometry.headerHeight.toFloat()),
                        )
                    }

                    // 斑马纹底色
                    if (zebraStriping && surfaceContainer != Color.Transparent) {
                        var y = geometry.headerHeight.toFloat()
                        for (r in geometry.rowHeights.indices) {
                            val rowH = geometry.rowHeights[r].toFloat()
                            if (r % 2 == 1 && rowH > 0f) {
                                drawRect(
                                    color = surfaceContainer,
                                    topLeft = Offset(0f, y),
                                    size = Size(widthF, rowH),
                                )
                            }
                            y += rowH
                        }
                    }

                    // 内部网格分隔线（外边框由外层 outerBorder 或卡片容器统一承担，避免重描）
                    if (cellBorder != null) {
                        val strokeWidth = cellBorder.width.toPx()
                        if (strokeWidth > 0f) {
                            val brush = cellBorder.brush
                            val isRtl = layoutDirection == LayoutDirection.Rtl

                            var x = 0
                            for (c in 0 until geometry.colWidths.size - 1) {
                                x += geometry.colWidths[c]
                                val lineX = if (isRtl) widthF - x.toFloat() else x.toFloat()
                                drawLine(
                                    brush = brush,
                                    start = Offset(lineX, 0f),
                                    end = Offset(lineX, heightF),
                                    strokeWidth = strokeWidth,
                                )
                            }

                            var y = geometry.headerHeight
                            if (geometry.headerHeight > 0 && geometry.rowHeights.isNotEmpty()) {
                                val lineY = y.toFloat()
                                drawLine(
                                    brush = brush,
                                    start = Offset(0f, lineY),
                                    end = Offset(widthF, lineY),
                                    strokeWidth = strokeWidth,
                                )
                            }
                            for (r in 0 until geometry.rowHeights.size - 1) {
                                y += geometry.rowHeights[r]
                                val lineY = y.toFloat()
                                drawLine(
                                    brush = brush,
                                    start = Offset(0f, lineY),
                                    end = Offset(widthF, lineY),
                                    strokeWidth = strokeWidth,
                                )
                            }
                        }
                    }
                },
                measurePolicy = measurePolicy,
            )
        }
    }
}

/**
 * 仅识别 Compose `SubcomposeLayout`（如 `BoxWithConstraints` / 第三方 `LatexBlock`）抛出的
 * `NoIntrinsicsMeasurePolicy` 异常；其他 `IllegalStateException` 一律原样上抛，不吞异常。
 */
internal fun isSubcomposeIntrinsicsUnsupported(error: IllegalStateException): Boolean {
    val message = error.message ?: return false
    return message.contains("SubcomposeLayout") &&
        message.contains("intrinsic measurements", ignoreCase = true)
}

internal fun createDataTableMeasurePolicy(
    columnCount: Int,
    rowCount: Int,
    hasHeader: Boolean,
    viewportMaxWidth: Int,
    cellPadding: Dp,
    columnMinWidths: List<Dp>,
    columnMaxWidths: List<Dp>,
    cellAlignment: Alignment,
    columnAlignments: List<Alignment>,
    bodyCellAlignment: ((row: Int, column: Int) -> Alignment?)?,
    stretchToFillWidth: Boolean,
    recording: RenderRecording? = null,
    instance: Int = 0,
    onGeometryMeasured: ((TableLayoutGeometry) -> Unit)? = null,
): MultiContentMeasurePolicy = MultiContentMeasurePolicy { measurables, incomingConstraints ->
    val totalCells = columnCount * (rowCount + if (hasHeader) 1 else 0)
    val cellPaddingPx = cellPadding.roundToPx().coerceAtLeast(0)
    val horizontalPaddingPx = cellPaddingPx * 2
    val verticalPaddingPx = cellPaddingPx * 2
    val minWidthsPx = IntArray(columnCount) { c -> toMinWidthPx(columnMinWidths.getOrNull(c)) }
    val maxWidthsPx = IntArray(columnCount) { c -> toMaxWidthPx(columnMaxWidths.getOrNull(c)) }

    val primaryPlaceables = arrayOfNulls<Placeable>(totalCells)
    var multiPlaceables: MutableMap<Int, Array<Placeable?>>? = null

    // ---------- 第一步：估算自然列宽并执行约束/比例拉伸 ----------
    // 常规单元格走 maxIntrinsicWidth；若内含不支持 intrinsic 的 SubcomposeLayout，
    // 则仅对该 measurable 执行一次有限宽预测量并缓存 Placeable，第二步跳过重测。
    val naturalStart = if (recording != null) System.nanoTime() else 0L
    val naturalContentWidths = IntArray(columnCount)
    for (slot in 0 until totalCells) {
        val c = slot % columnCount
        val cellMeasurables = measurables[slot]
        for (i in cellMeasurables.indices) {
            val measurable = cellMeasurables[i]
            val width = try {
                measurable.maxIntrinsicWidth(Constraints.Infinity)
            } catch (error: IllegalStateException) {
                if (!isSubcomposeIntrinsicsUnsupported(error)) throw error
                val fallbackConstraints = fallbackCellMeasureConstraints(
                    maxWidthPx = maxWidthsPx[c],
                    horizontalPaddingPx = horizontalPaddingPx,
                    viewportMaxWidth = viewportMaxWidth,
                )
                val measured = measurable.measure(fallbackConstraints)
                if (cellMeasurables.size == 1) {
                    primaryPlaceables[slot] = measured
                } else {
                    val map = multiPlaceables ?: HashMap<Int, Array<Placeable?>>().also {
                        multiPlaceables = it
                    }
                    val arr = map.getOrPut(slot) { arrayOfNulls(cellMeasurables.size) }
                    arr[i] = measured
                }
                measured.width
            }
            if (width > naturalContentWidths[c]) {
                naturalContentWidths[c] = width
            }
        }
    }
    val colWidths = computeTableColumnWidths(
        columnCount = columnCount,
        naturalContentWidths = naturalContentWidths,
        horizontalPaddingPx = horizontalPaddingPx,
        minWidthsPx = minWidthsPx,
        maxWidthsPx = maxWidthsPx,
        viewportMaxWidth = viewportMaxWidth,
        stretchToFillWidth = stretchToFillWidth,
    )
    recording?.finish(RenderPart.TABLE_NATURAL, naturalStart, instance, totalCells)

    // ---------- 第二步：按最终列宽单次受限测量其余单元格并求行高 ----------
    val fixedStart = if (recording != null) System.nanoTime() else 0L
    val colConstraints = Array(columnCount) { c ->
        cellMeasureConstraints(colWidths[c], horizontalPaddingPx)
    }

    fun measureCell(slot: Int, col: Int): Int {
        val cellMeasurables = measurables[slot]
        val cc = colConstraints[col]
        return when (cellMeasurables.size) {
            0 -> 0
            1 -> {
                val placeable = primaryPlaceables[slot] ?: cellMeasurables[0].measure(cc).also {
                    primaryPlaceables[slot] = it
                }
                placeable.height
            }
            else -> {
                val map = multiPlaceables ?: HashMap<Int, Array<Placeable?>>().also {
                    multiPlaceables = it
                }
                val arr = map.getOrPut(slot) { arrayOfNulls(cellMeasurables.size) }
                var maxH = 0
                for (i in cellMeasurables.indices) {
                    val p = arr[i] ?: cellMeasurables[i].measure(cc).also { arr[i] = it }
                    if (p.height > maxH) maxH = p.height
                }
                maxH
            }
        }
    }

    val headerHeight = if (hasHeader) {
        val headerContentHeights = IntArray(columnCount) { c -> measureCell(c, c) }
        computeTableRowHeight(headerContentHeights, verticalPaddingPx)
    } else {
        0
    }

    val bodySlotOffset = if (hasHeader) columnCount else 0
    val rowContentHeights = IntArray(columnCount)
    val rowHeights = IntArray(rowCount) { r ->
        val rowBase = bodySlotOffset + r * columnCount
        for (c in 0 until columnCount) {
            rowContentHeights[c] = measureCell(rowBase + c, c)
        }
        computeTableRowHeight(rowContentHeights, verticalPaddingPx)
    }
    recording?.finish(RenderPart.TABLE_FIXED, fixedStart, instance, totalCells)

    val geometry = TableLayoutGeometry(
        colWidths = colWidths,
        headerHeight = headerHeight,
        rowHeights = rowHeights,
    )
    if (!isLookingAhead) {
        onGeometryMeasured?.invoke(geometry)
    }

    val maxAllowedWidth = incomingConstraints.maxWidth.coerceAtMost(MAX_LAYOUT_DIMENSION)
    val maxAllowedHeight = incomingConstraints.maxHeight.coerceAtMost(MAX_LAYOUT_DIMENSION)
    val finalWidth = geometry.tableWidth.coerceIn(
        incomingConstraints.minWidth.coerceAtMost(maxAllowedWidth),
        maxAllowedWidth,
    )
    val finalHeight = geometry.tableHeight.coerceIn(
        incomingConstraints.minHeight.coerceAtMost(maxAllowedHeight),
        maxAllowedHeight,
    )

    // ---------- 第三步：按行列几何与对齐方式放置 ----------
    layout(finalWidth, finalHeight) {
        fun placeSlot(
            slot: Int,
            cellStartX: Int,
            cellY: Int,
            colWidth: Int,
            rowHeight: Int,
            alignment: Alignment,
        ) {
            val single = primaryPlaceables[slot]
            if (single != null) {
                val pos = computeCellPosition(
                    cellStartX = cellStartX,
                    cellY = cellY,
                    colWidth = colWidth,
                    rowHeight = rowHeight,
                    cellPaddingPx = cellPaddingPx,
                    childWidth = single.width,
                    childHeight = single.height,
                    tableWidth = finalWidth,
                    alignment = alignment,
                    layoutDirection = layoutDirection,
                )
                single.place(pos.x, pos.y)
                return
            }
            val multi = multiPlaceables?.get(slot) ?: return
            for (i in multi.indices) {
                val p = multi[i] ?: continue
                val pos = computeCellPosition(
                    cellStartX = cellStartX,
                    cellY = cellY,
                    colWidth = colWidth,
                    rowHeight = rowHeight,
                    cellPaddingPx = cellPaddingPx,
                    childWidth = p.width,
                    childHeight = p.height,
                    tableWidth = finalWidth,
                    alignment = alignment,
                    layoutDirection = layoutDirection,
                )
                p.place(pos.x, pos.y)
            }
        }

        if (hasHeader) {
            var x = 0
            for (c in 0 until columnCount) {
                val alignment = columnAlignments.getOrNull(c) ?: cellAlignment
                placeSlot(c, x, 0, colWidths[c], headerHeight, alignment)
                x += colWidths[c]
            }
        }

        var y = headerHeight
        for (r in 0 until rowCount) {
            var x = 0
            val rowBase = bodySlotOffset + r * columnCount
            val rowH = rowHeights[r]
            for (c in 0 until columnCount) {
                val alignment = bodyCellAlignment?.invoke(r, c)
                    ?: columnAlignments.getOrNull(c)
                    ?: cellAlignment
                placeSlot(rowBase + c, x, y, colWidths[c], rowH, alignment)
                x += colWidths[c]
            }
            y += rowH
        }
    }
}

private fun Density.toMinWidthPx(dp: Dp?): Int {
    if (dp == null || !dp.isSpecified || !dp.isFinite) return 0
    return dp.roundToPx().coerceAtLeast(0)
}

private fun Density.toMaxWidthPx(dp: Dp?): Int {
    if (dp == null || !dp.isSpecified || !dp.isFinite) return Int.MAX_VALUE
    return dp.roundToPx().coerceAtLeast(0)
}

// -------------------- 示例 --------------------
@Preview(showBackground = true)
@Composable
private fun DataTablePreview() {
    Surface {
        val headers = listOf<@Composable () -> Unit>(
            { Text("Semester", style = MaterialTheme.typography.labelLarge) },
            { Text("Attendance", style = MaterialTheme.typography.labelLarge) },
            { Text("Notes / Example", style = MaterialTheme.typography.labelLarge) },
        )

        val rows = listOf<List<@Composable () -> Unit>>(
            listOf<@Composable () -> Unit>(
                { Text("Fall 2024") },
                { Text("Excellent", style = MaterialTheme.typography.bodyMedium) },
                { Text("x² + y² = 1") },
            ),
            listOf(
                { Text("Fall 2024") },
                { Text("Good", style = MaterialTheme.typography.bodyMedium) },
                { Text("∑ k = n(n+1)/2", maxLines = 2, overflow = TextOverflow.Ellipsis) },
            ),
            listOf(
                { Text("Fall 2024") },
                { Text("Fair", style = MaterialTheme.typography.bodyMedium) },
                { Text("这行更高会把整行拉齐! 这是一个很长的文本用来测试换行功能!\nhaha") },
            ),
        )

        DataTable(
            headers = headers,
            rows = rows,
            columnMinWidths = listOf(60.dp, 100.dp, 80.dp),
            columnMaxWidths = listOf(120.dp, 100.dp, 200.dp),
            zebraStriping = false,
        )
    }
}
