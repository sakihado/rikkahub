package me.rerere.ui.table

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.max

/**
 * 表格一次测量完成后的几何快照，供放置阶段与背景/网格线绘制阶段共享。
 */
internal class TableLayoutGeometry(
    val colWidths: IntArray,
    val headerHeight: Int,
    val rowHeights: IntArray,
) {
    val columnCount: Int get() = colWidths.size
    val rowCount: Int get() = rowHeights.size
    val tableWidth: Int = colWidths.sum()
    val tableHeight: Int = headerHeight + rowHeights.sum()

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
    val safePadding = horizontalPaddingPx.coerceAtLeast(0).toLong()
    val colWidths = IntArray(columnCount) { c ->
        val natural = naturalContentWidths.getOrElse(c) { 0 }.coerceAtLeast(0).toLong()
        val minW = minWidthsPx.getOrElse(c) { 0 }.coerceAtLeast(0).toLong()
        val maxW = maxWidthsPx.getOrElse(c) { Int.MAX_VALUE }.coerceAtLeast(0).toLong()
        val raw = natural + safePadding
        raw.coerceAtLeast(minW).coerceAtMost(maxW).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    val naturalWidth = colWidths.sumOf { it.toLong() }
    if (stretchToFillWidth &&
        viewportMaxWidth != Constraints.Infinity &&
        viewportMaxWidth != Int.MAX_VALUE &&
        viewportMaxWidth.toLong() > naturalWidth &&
        naturalWidth > 0L
    ) {
        val extra = viewportMaxWidth.toLong() - naturalWidth
        var distributed = 0L
        for (c in 0 until columnCount) {
            val add = if (c == columnCount - 1) {
                extra - distributed
            } else {
                extra * colWidths[c].toLong() / naturalWidth
            }
            colWidths[c] = (colWidths[c].toLong() + add).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            distributed += add
        }
    }

    return colWidths
}

/**
 * 计算单行高度：至少保留上下内边距，避免空行塌陷为 0。
 */
internal fun computeTableRowHeight(
    contentHeights: IntArray,
    verticalPaddingPx: Int,
): Int {
    val safePadding = verticalPaddingPx.coerceAtLeast(0).toLong()
    val maxContent = contentHeights.maxOfOrNull { it.coerceAtLeast(0) }?.toLong() ?: 0L
    return (maxContent + safePadding).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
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
