package me.rerere.ui.table

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.max

/**
 * Compose [Constraints] 在高度无界（`maxHeight = Infinity`）时可表示的最大有限宽度（`(1 shl 18) - 2`）。
 */
internal const val MAX_CELL_CONSTRAINT_WIDTH = 262_142

/**
 * Compose `MeasureScope.layout(width, height)` 允许的最大单轴尺寸（`(1 shl 24) - 1`）。
 */
internal const val MAX_LAYOUT_DIMENSION = 16_777_215

/**
 * 表格一次测量完成后的几何快照，供放置阶段与背景/网格线绘制阶段共享。
 * 宽高求和采用饱和 Long 运算并收敛到 Compose 布局可表示范围内，避免极端输入下 Int 溢出或越界。
 */
internal class TableLayoutGeometry(
    val colWidths: IntArray,
    val headerHeight: Int,
    val rowHeights: IntArray,
) {
    val columnCount: Int get() = colWidths.size
    val rowCount: Int get() = rowHeights.size
    val tableWidth: Int = colWidths
        .sumOf { it.coerceAtLeast(0).toLong() }
        .coerceAtMost(MAX_LAYOUT_DIMENSION.toLong())
        .toInt()
    val tableHeight: Int = (
        headerHeight.coerceAtLeast(0).toLong() +
            rowHeights.sumOf { it.coerceAtLeast(0).toLong() }
        ).coerceAtMost(MAX_LAYOUT_DIMENSION.toLong()).toInt()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TableLayoutGeometry) return false
        return headerHeight == other.headerHeight &&
            colWidths.contentEquals(other.colWidths) &&
            rowHeights.contentEquals(other.rowHeights)
    }

    override fun hashCode(): Int {
        var result = colWidths.contentHashCode()
        result = 31 * result + headerHeight
        result = 31 * result + rowHeights.contentHashCode()
        return result
    }
}

internal fun resolveTableColumnCount(headerCount: Int, rowSizes: List<Int>): Int {
    val maxRowSize = rowSizes.maxOfOrNull { it.coerceAtLeast(0) } ?: 0
    return max(headerCount.coerceAtLeast(0), maxRowSize)
}

/**
 * 根据每列自然内容宽度、单元格横向内边距、列宽上下限与视口宽度计算最终列宽。
 * 单列宽度始终收敛在 `[0, MAX_CELL_CONSTRAINT_WIDTH]` 内，保证后续构造单元格 [Constraints] 恒合法。
 */
internal fun computeTableColumnWidths(
    columnCount: Int,
    naturalContentWidths: IntArray,
    horizontalPaddingPx: Int,
    minWidthsPx: IntArray,
    maxWidthsPx: IntArray,
    viewportMaxWidth: Int,
    stretchToFillWidth: Boolean,
): IntArray {
    if (columnCount <= 0) return IntArray(0)
    val maxCellWidthLong = MAX_CELL_CONSTRAINT_WIDTH.toLong()
    val safePadding = horizontalPaddingPx.coerceAtLeast(0).toLong()
    val colWidths = IntArray(columnCount) { c ->
        val natural = naturalContentWidths.getOrElse(c) { 0 }.coerceAtLeast(0).toLong()
        val minW = minWidthsPx.getOrElse(c) { 0 }.coerceAtLeast(0).toLong()
        val maxW = maxWidthsPx.getOrElse(c) { Int.MAX_VALUE }.coerceAtLeast(0).toLong()
        val raw = natural + safePadding
        raw.coerceAtLeast(minW).coerceAtMost(maxW).coerceAtMost(maxCellWidthLong).toInt()
    }

    val naturalWidth = colWidths.sumOf { it.toLong() }
    val stretchTarget = minOf(
        viewportMaxWidth.toLong(),
        MAX_LAYOUT_DIMENSION.toLong(),
        columnCount.toLong() * maxCellWidthLong,
    )
    if (stretchToFillWidth &&
        viewportMaxWidth != Constraints.Infinity &&
        viewportMaxWidth != Int.MAX_VALUE &&
        stretchTarget > naturalWidth &&
        naturalWidth > 0L
    ) {
        val extra = stretchTarget - naturalWidth
        var remaining = extra
        for (c in 0 until columnCount) {
            val current = colWidths[c].toLong()
            val room = maxCellWidthLong - current
            if (room <= 0L || remaining <= 0L) continue
            val share = if (c == columnCount - 1) {
                remaining
            } else {
                (extra * current / naturalWidth).coerceAtMost(remaining)
            }
            val add = share.coerceAtMost(room)
            colWidths[c] = (current + add).toInt()
            remaining -= add
        }
        // 若末列触达单列上限仍有余量，顺次分配给尚未触顶的列
        if (remaining > 0L) {
            for (c in 0 until columnCount) {
                if (remaining <= 0L) break
                val room = maxCellWidthLong - colWidths[c].toLong()
                if (room > 0L) {
                    val add = remaining.coerceAtMost(room)
                    colWidths[c] += add.toInt()
                    remaining -= add
                }
            }
        }
    }

    return colWidths
}

/**
 * 构造单个单元格受限测量 [Constraints]：保证 maxWidth 恒处于 Compose 18-bit 可表示范围。
 */
internal fun cellMeasureConstraints(
    colWidth: Int,
    horizontalPaddingPx: Int,
): Constraints {
    val contentMaxWidth = (colWidth.toLong() - horizontalPaddingPx.coerceAtLeast(0).toLong())
        .coerceIn(0L, MAX_CELL_CONSTRAINT_WIDTH.toLong())
        .toInt()
    return Constraints(
        minWidth = 0,
        maxWidth = contentMaxWidth,
        minHeight = 0,
        maxHeight = Constraints.Infinity,
    )
}

/**
 * 为不支持 intrinsic 查询的 `SubcomposeLayout` 单元格构造单次预测量约束：
 * 优先使用列上限；列无上限时退回有限视口宽度，避免内部横向滚动容器因无限宽约束崩溃。
 */
internal fun fallbackCellMeasureConstraints(
    maxWidthPx: Int,
    horizontalPaddingPx: Int,
    viewportMaxWidth: Int,
): Constraints {
    val boundPx = when {
        maxWidthPx != Int.MAX_VALUE -> maxWidthPx
        viewportMaxWidth != Constraints.Infinity && viewportMaxWidth != Int.MAX_VALUE -> viewportMaxWidth
        else -> Int.MAX_VALUE
    }
    if (boundPx == Int.MAX_VALUE) {
        return Constraints(
            minWidth = 0,
            maxWidth = Constraints.Infinity,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )
    }
    return cellMeasureConstraints(boundPx, horizontalPaddingPx)
}

/**
 * 计算单行高度：至少保留上下内边距，避免空行塌陷为 0，并收敛到 Compose 布局上限。
 */
internal fun computeTableRowHeight(
    contentHeights: IntArray,
    verticalPaddingPx: Int,
): Int {
    val safePadding = verticalPaddingPx.coerceAtLeast(0).toLong()
    val maxContent = contentHeights.maxOfOrNull { it.coerceAtLeast(0) }?.toLong() ?: 0L
    return (maxContent + safePadding).coerceAtMost(MAX_LAYOUT_DIMENSION.toLong()).toInt()
}

/**
 * 计算单元格内容在表格物理坐标系中的放置位置（兼容 LTR/RTL 与列/单元格对齐覆盖）。
 */
internal fun computeCellPosition(
    cellStartX: Int,
    cellY: Int,
    colWidth: Int,
    rowHeight: Int,
    cellPaddingPx: Int,
    childWidth: Int,
    childHeight: Int,
    tableWidth: Int,
    alignment: Alignment,
    layoutDirection: LayoutDirection,
): IntOffset {
    val safePad = cellPaddingPx.coerceAtLeast(0)
    val innerWidth = (colWidth - safePad * 2).coerceAtLeast(0)
    val innerHeight = (rowHeight - safePad * 2).coerceAtLeast(0)
    val physicalCellX = if (layoutDirection == LayoutDirection.Rtl) {
        tableWidth - cellStartX - colWidth
    } else {
        cellStartX
    }
    val aligned = alignment.align(
        size = IntSize(childWidth, childHeight),
        space = IntSize(innerWidth, innerHeight),
        layoutDirection = layoutDirection,
    )
    return IntOffset(
        x = physicalCellX + safePad + aligned.x,
        y = cellY + safePad + aligned.y,
    )
}
