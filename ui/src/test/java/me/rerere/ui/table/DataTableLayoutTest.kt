package me.rerere.ui.table

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DataTableLayoutTest {

    @Test
    fun `stretches narrow table proportionally and puts rounding remainder in last column`() {
        val widths = computeTableColumnWidths(
            columnCount = 3,
            naturalContentWidths = intArrayOf(84, 184, 284),
            horizontalPaddingPx = 16,
            minWidthsPx = intArrayOf(0, 0, 0),
            maxWidthsPx = intArrayOf(600, 600, 600),
            viewportMaxWidth = 1000,
            stretchToFillWidth = true,
        )
        // 自然总宽 = 100 + 200 + 300 = 600，extra = 400
        // col0: +400*100/600 = +66 -> 166
        // col1: +400*200/600 = +133 -> 333
        // col2: +400 - 199 = +201 -> 501
        assertArrayEquals(intArrayOf(166, 333, 501), widths)
        assertEquals(1000, widths.sum())
    }

    @Test
    fun `does not stretch when stretchToFillWidth is false or viewport is unbounded`() {
        val noStretch = computeTableColumnWidths(
            columnCount = 2,
            naturalContentWidths = intArrayOf(80, 120),
            horizontalPaddingPx = 20,
            minWidthsPx = intArrayOf(0, 0),
            maxWidthsPx = intArrayOf(400, 400),
            viewportMaxWidth = 900,
            stretchToFillWidth = false,
        )
        assertArrayEquals(intArrayOf(100, 140), noStretch)

        val unboundedViewport = computeTableColumnWidths(
            columnCount = 2,
            naturalContentWidths = intArrayOf(80, 120),
            horizontalPaddingPx = 20,
            minWidthsPx = intArrayOf(0, 0),
            maxWidthsPx = intArrayOf(400, 400),
            viewportMaxWidth = Constraints.Infinity,
            stretchToFillWidth = true,
        )
        assertArrayEquals(intArrayOf(100, 140), unboundedViewport)
    }

    @Test
    fun `truncates wide columns at maxWidth, enforces minWidth, and preserves overflow for scrolling`() {
        val widths = computeTableColumnWidths(
            columnCount = 3,
            naturalContentWidths = intArrayOf(20, 950, 500),
            horizontalPaddingPx = 16,
            minWidthsPx = intArrayOf(120, 120, 80),
            maxWidthsPx = intArrayOf(300, 300, Int.MAX_VALUE),
            viewportMaxWidth = 600,
            stretchToFillWidth = true,
        )
        // col0: 20+16=36 -> min 120
        // col1: 950+16=966 -> max 300
        // col2: 500+16=516 (unbounded max)
        // 总宽 936 > viewport 600 -> 不压缩也不拉伸
        assertArrayEquals(intArrayOf(120, 300, 516), widths)
        assertEquals(936, widths.sum())
    }

    @Test
    fun `handles contradictory min greater than max and large inputs without overflow`() {
        val widths = computeTableColumnWidths(
            columnCount = 2,
            naturalContentWidths = intArrayOf(Int.MAX_VALUE, -50),
            horizontalPaddingPx = 16,
            minWidthsPx = intArrayOf(200, 150),
            maxWidthsPx = intArrayOf(Int.MAX_VALUE, 100),
            viewportMaxWidth = 500,
            stretchToFillWidth = true,
        )
        // col0 不因 Int.MAX_VALUE + 16 溢出为负数；col1 在 min > max 时以 max 为上界
        assertArrayEquals(intArrayOf(Int.MAX_VALUE, 100), widths)
    }

    @Test
    fun `resolves empty and ragged header or row bounds safely`() {
        assertEquals(0, resolveTableColumnCount(0, emptyList()))
        assertEquals(0, resolveTableColumnCount(0, listOf(0, 0)))
        assertEquals(4, resolveTableColumnCount(2, listOf(1, 4, 0, 3)))
        assertEquals(3, resolveTableColumnCount(3, emptyList()))

        assertArrayEquals(
            IntArray(0),
            computeTableColumnWidths(
                columnCount = 0,
                naturalContentWidths = intArrayOf(),
                horizontalPaddingPx = 8,
                minWidthsPx = intArrayOf(),
                maxWidthsPx = intArrayOf(),
                viewportMaxWidth = 500,
                stretchToFillWidth = true,
            ),
        )

        // 不等长数组输入不会越界，缺省列按 0 / Int.MAX_VALUE 补齐
        val ragged = computeTableColumnWidths(
            columnCount = 3,
            naturalContentWidths = intArrayOf(50),
            horizontalPaddingPx = 10,
            minWidthsPx = intArrayOf(80),
            maxWidthsPx = intArrayOf(200),
            viewportMaxWidth = 300,
            stretchToFillWidth = false,
        )
        assertArrayEquals(intArrayOf(80, 10, 10), ragged)
    }

    @Test
    fun `computes row height keeping vertical padding for empty rows`() {
        assertEquals(16, computeTableRowHeight(intArrayOf(), verticalPaddingPx = 16))
        assertEquals(16, computeTableRowHeight(intArrayOf(0, 0, 0), verticalPaddingPx = 16))
        assertEquals(96, computeTableRowHeight(intArrayOf(24, 80, 48), verticalPaddingPx = 16))
    }

    @Test
    fun `aligns cells accurately in both LTR and RTL`() {
        // cell: startX=100, y=40, colWidth=200, rowHeight=80, pad=10 -> inner 180x60; child 40x20; tableWidth=500
        assertEquals(
            IntOffset(110, 70),
            computeCellPosition(
                cellStartX = 100,
                cellY = 40,
                colWidth = 200,
                rowHeight = 80,
                cellPaddingPx = 10,
                childWidth = 40,
                childHeight = 20,
                tableWidth = 500,
                alignment = Alignment.CenterStart,
                layoutDirection = LayoutDirection.Ltr,
            ),
        )
        assertEquals(
            IntOffset(180, 70),
            computeCellPosition(
                cellStartX = 100,
                cellY = 40,
                colWidth = 200,
                rowHeight = 80,
                cellPaddingPx = 10,
                childWidth = 40,
                childHeight = 20,
                tableWidth = 500,
                alignment = Alignment.Center,
                layoutDirection = LayoutDirection.Ltr,
            ),
        )
        assertEquals(
            IntOffset(250, 70),
            computeCellPosition(
                cellStartX = 100,
                cellY = 40,
                colWidth = 200,
                rowHeight = 80,
                cellPaddingPx = 10,
                childWidth = 40,
                childHeight = 20,
                tableWidth = 500,
                alignment = Alignment.CenterEnd,
                layoutDirection = LayoutDirection.Ltr,
            ),
        )

        // RTL: physicalCellX = 500 - 100 - 200 = 200 (occupies [200, 400], inner [210, 390])
        // CenterStart in RTL aligns to the right edge of inner space: 210 + (180 - 40) = 350
        assertEquals(
            IntOffset(350, 70),
            computeCellPosition(
                cellStartX = 100,
                cellY = 40,
                colWidth = 200,
                rowHeight = 80,
                cellPaddingPx = 10,
                childWidth = 40,
                childHeight = 20,
                tableWidth = 500,
                alignment = Alignment.CenterStart,
                layoutDirection = LayoutDirection.Rtl,
            ),
        )
        // CenterEnd in RTL aligns to the left edge of inner space: 210 + 0 = 210
        assertEquals(
            IntOffset(210, 70),
            computeCellPosition(
                cellStartX = 100,
                cellY = 40,
                colWidth = 200,
                rowHeight = 80,
                cellPaddingPx = 10,
                childWidth = 40,
                childHeight = 20,
                tableWidth = 500,
                alignment = Alignment.CenterEnd,
                layoutDirection = LayoutDirection.Rtl,
            ),
        )
    }

    @Test
    fun `table geometry uses structural equality and totals`() {
        val g1 = TableLayoutGeometry(intArrayOf(100, 200), headerHeight = 40, rowHeights = intArrayOf(30, 50))
        val g2 = TableLayoutGeometry(intArrayOf(100, 200), headerHeight = 40, rowHeights = intArrayOf(30, 50))
        val g3 = TableLayoutGeometry(intArrayOf(100, 200), headerHeight = 40, rowHeights = intArrayOf(35, 45))

        assertEquals(300, g1.tableWidth)
        assertEquals(120, g1.tableHeight)
        assertEquals(g1, g2)
        assertEquals(g1.hashCode(), g2.hashCode())
        assertNotEquals(g1, g3)
    }
}
