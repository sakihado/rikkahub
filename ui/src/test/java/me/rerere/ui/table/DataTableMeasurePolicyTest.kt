package me.rerere.ui.table

import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.rerere.ui.diagnostics.RenderPart
import me.rerere.ui.diagnostics.RenderRecording
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 直接在 JVM 中驱动编译后的 [createDataTableMeasurePolicy]，覆盖：
 * - SubcomposeLayout（如 BoxWithConstraints / BetterText LatexBlock）不支持 intrinsic 查询时的单次测量兼容；
 * - 常规单元格与 SubcomposeLayout 单元格在同一表格中均严格只 measure 一次；
 * - 无关异常绝不被吞掉；
 * - Lookahead 阶段不覆写绘制几何、极端尺寸不触发 Constraints/layout 崩溃。
 */
class DataTableMeasurePolicyTest {

    private companion object {
        // 与 androidx.compose.ui.layout.LayoutNodeSubcompositionsState.NoIntrinsicsMessage 一致
        const val SUBCOMPOSE_NO_INTRINSICS_MESSAGE =
            "Asking for intrinsic measurements of SubcomposeLayout layouts is not supported. " +
                "This includes components that are built on top of SubcomposeLayout, such as lazy lists, BoxWithConstraints, TabRow, etc."
    }

    @Test
    fun `handles SubcomposeLayout cell without crashing and measures every cell at most once`() {
        val header0 = FakeMeasurable(naturalWidth = 60, naturalHeight = 20)
        val header1 = FakeMeasurable(naturalWidth = 80, naturalHeight = 20)
        // 模拟 BetterText LatexBlock / BoxWithConstraints（内含 horizontalScroll 要求有限最大宽）
        val mathSubcomposeCell = FakeMeasurable(
            naturalWidth = 140,
            naturalHeight = 48,
            intrinsicError = IllegalStateException(SUBCOMPOSE_NO_INTRINSICS_MESSAGE),
            requireBoundedWidthOnMeasure = true,
        )
        val siblingTextCell = FakeMeasurable(naturalWidth = 100, naturalHeight = 24)

        var recordedGeometry: TableLayoutGeometry? = null
        val policy = createDataTableMeasurePolicy(
            columnCount = 2,
            rowCount = 1,
            hasHeader = true,
            viewportMaxWidth = 500,
            cellPadding = 4.dp,
            columnMinWidths = listOf(80.dp, 80.dp),
            columnMaxWidths = listOf(200.dp, 200.dp),
            cellAlignment = Alignment.CenterStart,
            columnAlignments = emptyList(),
            bodyCellAlignment = null,
            stretchToFillWidth = true,
            onGeometryMeasured = { recordedGeometry = it },
        )

        val scope = FakeMeasureScope(density = 1f)
        val result = with(policy) {
            scope.measure(
                measurables = listOf(
                    listOf(header0),
                    listOf(header1),
                    listOf(mathSubcomposeCell),
                    listOf(siblingTextCell),
                ),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        result.placeChildren()

        // 每个 Measurable 严格只 measure 一次
        assertEquals(1, header0.measureCount)
        assertEquals(1, header1.measureCount)
        assertEquals(1, mathSubcomposeCell.measureCount)
        assertEquals(1, siblingTextCell.measureCount)

        // SubcomposeLayout 单元格在回退预测量时拿到列上限减内边距（200 - 8 = 192）的有界约束
        assertEquals(192, mathSubcomposeCell.lastConstraints!!.maxWidth)
        // 最终总宽按比例拉伸铺满视口 500：col0 自然 148，col1 自然 108，合计 256 -> 拉伸到 500
        val geometry = recordedGeometry!!
        assertEquals(500, geometry.tableWidth)
        assertEquals(500, result.width)
        // 表头高 20 + 8 = 28；数据行高 max(48, 24) + 8 = 56
        assertEquals(28, geometry.headerHeight)
        assertArrayEquals(intArrayOf(56), geometry.rowHeights)
        assertEquals(84, result.height)
        // 同行普通单元格拿到的是拉伸后的最终列宽，而非拉伸前宽度
        assertEquals(geometry.colWidths[1] - 8, siblingTextCell.lastConstraints!!.maxWidth)
    }

    @Test
    fun `bounds SubcomposeLayout cell to viewport when columnMaxWidths is unbounded`() {
        val unboundedSubcomposeCell = FakeMeasurable(
            naturalWidth = 120,
            naturalHeight = 36,
            intrinsicError = IllegalStateException(SUBCOMPOSE_NO_INTRINSICS_MESSAGE),
            requireBoundedWidthOnMeasure = true,
        )
        val policy = createDataTableMeasurePolicy(
            columnCount = 1,
            rowCount = 1,
            hasHeader = false,
            viewportMaxWidth = 360,
            cellPadding = 6.dp,
            columnMinWidths = emptyList(),
            columnMaxWidths = emptyList(),
            cellAlignment = Alignment.CenterStart,
            columnAlignments = emptyList(),
            bodyCellAlignment = null,
            stretchToFillWidth = true,
        )

        val result = with(policy) {
            FakeMeasureScope(density = 1f).measure(
                measurables = listOf(listOf(unboundedSubcomposeCell)),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        assertEquals(1, unboundedSubcomposeCell.measureCount)
        assertEquals(360 - 12, unboundedSubcomposeCell.lastConstraints!!.maxWidth)
        assertEquals(360, result.width)
        assertEquals(48, result.height)
    }

    @Test
    fun `handles mixed multi-measurable cell where one child is SubcomposeLayout`() {
        val normal = FakeMeasurable(naturalWidth = 70, naturalHeight = 20)
        val subcompose = FakeMeasurable(
            naturalWidth = 110,
            naturalHeight = 40,
            intrinsicError = IllegalStateException(SUBCOMPOSE_NO_INTRINSICS_MESSAGE),
            requireBoundedWidthOnMeasure = true,
        )

        val policy = createDataTableMeasurePolicy(
            columnCount = 1,
            rowCount = 1,
            hasHeader = false,
            viewportMaxWidth = 300,
            cellPadding = 4.dp,
            columnMinWidths = listOf(60.dp),
            columnMaxWidths = listOf(200.dp),
            cellAlignment = Alignment.CenterStart,
            columnAlignments = emptyList(),
            bodyCellAlignment = null,
            stretchToFillWidth = false,
        )

        val result = with(policy) {
            FakeMeasureScope(density = 1f).measure(
                measurables = listOf(listOf(normal, subcompose)),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        result.placeChildren()

        assertEquals(1, normal.measureCount)
        assertEquals(1, subcompose.measureCount)
        assertEquals(118, result.width) // max(70, 110) + 8
        assertEquals(48, result.height) // max(20, 40) + 8
        assertNotNull(normal.placedAt)
        assertNotNull(subcompose.placedAt)
    }

    @Test
    fun `never swallows unrelated IllegalStateException or other runtime exceptions`() {
        for (boom in listOf(
            IllegalStateException("unrelated state bug"),
            NullPointerException("unexpected null"),
        )) {
            val badCell = FakeMeasurable(naturalWidth = 50, naturalHeight = 20, intrinsicError = boom)
            val policy = createDataTableMeasurePolicy(
                columnCount = 1,
                rowCount = 1,
                hasHeader = false,
                viewportMaxWidth = 300,
                cellPadding = 4.dp,
                columnMinWidths = emptyList(),
                columnMaxWidths = emptyList(),
                cellAlignment = Alignment.CenterStart,
                columnAlignments = emptyList(),
                bodyCellAlignment = null,
                stretchToFillWidth = false,
            )
            try {
                with(policy) {
                    FakeMeasureScope(density = 1f).measure(
                        measurables = listOf(listOf(badCell)),
                        constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
                    )
                }
                fail("Expected exception ${boom::class.simpleName} to propagate")
            } catch (thrown: Throwable) {
                assertTrue(thrown === boom)
            }
        }
    }

    @Test
    fun `skips geometry publish during lookahead and records diagnostics spans`() {
        val recording = RenderRecording()
        var published: TableLayoutGeometry? = null
        val cell = FakeMeasurable(naturalWidth = 100, naturalHeight = 30)
        val policy = createDataTableMeasurePolicy(
            columnCount = 1,
            rowCount = 1,
            hasHeader = false,
            viewportMaxWidth = 200,
            cellPadding = 4.dp,
            columnMinWidths = emptyList(),
            columnMaxWidths = emptyList(),
            cellAlignment = Alignment.CenterStart,
            columnAlignments = emptyList(),
            bodyCellAlignment = null,
            stretchToFillWidth = false,
            recording = recording,
            instance = 7,
            onGeometryMeasured = { published = it },
        )

        with(policy) {
            FakeMeasureScope(density = 1f, isLookingAhead = true).measure(
                measurables = listOf(listOf(cell)),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        assertNull(published)

        val cellMain = FakeMeasurable(naturalWidth = 100, naturalHeight = 30)
        with(policy) {
            FakeMeasureScope(density = 1f, isLookingAhead = false).measure(
                measurables = listOf(listOf(cellMain)),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        assertNotNull(published)
        val spans = recording.spans()
        assertTrue(spans.any { it.part == RenderPart.TABLE_NATURAL && it.instance == 7 && it.count == 1 })
        assertTrue(spans.any { it.part == RenderPart.TABLE_FIXED && it.instance == 7 && it.count == 1 })
    }

    @Test
    fun `survives extreme cell widths and heights without violating Compose limits`() {
        val extreme = FakeMeasurable(naturalWidth = Int.MAX_VALUE, naturalHeight = Int.MAX_VALUE)
        val policy = createDataTableMeasurePolicy(
            columnCount = 1,
            rowCount = 1,
            hasHeader = false,
            viewportMaxWidth = 400,
            cellPadding = 4.dp,
            columnMinWidths = emptyList(),
            columnMaxWidths = emptyList(),
            cellAlignment = Alignment.CenterStart,
            columnAlignments = emptyList(),
            bodyCellAlignment = null,
            stretchToFillWidth = true,
        )
        val result = with(policy) {
            FakeMeasureScope(density = 1f).measure(
                measurables = listOf(listOf(extreme)),
                constraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity),
            )
        }
        assertEquals(MAX_CELL_CONSTRAINT_WIDTH, result.width)
        assertEquals(MAX_LAYOUT_DIMENSION, result.height)
    }

    private class FakeMeasurable(
        private val naturalWidth: Int,
        private val naturalHeight: Int,
        private val intrinsicError: Throwable? = null,
        private val requireBoundedWidthOnMeasure: Boolean = false,
    ) : Measurable {
        override val parentData: Any? = null
        var measureCount = 0
        var lastConstraints: Constraints? = null
        var placedAt: IntOffset? = null

        override fun minIntrinsicWidth(height: Int): Int {
            intrinsicError?.let { throw it }
            return naturalWidth
        }

        override fun maxIntrinsicWidth(height: Int): Int {
            intrinsicError?.let { throw it }
            return naturalWidth
        }

        override fun minIntrinsicHeight(width: Int): Int {
            intrinsicError?.let { throw it }
            return naturalHeight
        }

        override fun maxIntrinsicHeight(width: Int): Int {
            intrinsicError?.let { throw it }
            return naturalHeight
        }

        override fun measure(constraints: Constraints): Placeable {
            measureCount++
            if (measureCount > 1) {
                throw IllegalStateException("measure() may not be called multiple times on the same Measurable")
            }
            if (requireBoundedWidthOnMeasure && !constraints.hasBoundedWidth) {
                throw IllegalStateException("Horizontally scrollable component was measured with an infinity maximum width constraints")
            }
            lastConstraints = constraints
            val measuredWidth = naturalWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            val measuredHeight = naturalHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            return FakePlaceable(measuredWidth, measuredHeight) { offset -> placedAt = offset }
        }
    }

    private class FakePlaceable(
        w: Int,
        h: Int,
        private val onPlace: (IntOffset) -> Unit,
    ) : Placeable() {
        init {
            measuredSize = IntSize(w, h)
        }

        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified

        override fun placeAt(
            position: IntOffset,
            zIndex: Float,
            layerBlock: (GraphicsLayerScope.() -> Unit)?,
        ) {
            onPlace(position)
        }
    }

    private class FakeMeasureScope(
        override val density: Float,
        override val fontScale: Float = 1f,
        override val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        override val isLookingAhead: Boolean = false,
    ) : MeasureScope {
        override fun layout(
            width: Int,
            height: Int,
            alignmentLines: Map<AlignmentLine, Int>,
            rulers: (androidx.compose.ui.layout.RulerScope.() -> Unit)?,
            placementBlock: Placeable.PlacementScope.() -> Unit,
        ): MeasureResult {
            if ((width and 0xFF000000.toInt()) != 0 || (height and 0xFF000000.toInt()) != 0) {
                throw IllegalStateException("Size($width x $height) is out of range")
            }
            return object : MeasureResult {
                override val width: Int = width
                override val height: Int = height
                override val alignmentLines: Map<AlignmentLine, Int> = alignmentLines
                override fun placeChildren() {
                    val scope = object : Placeable.PlacementScope() {
                        override val parentWidth: Int = width
                        override val parentLayoutDirection: LayoutDirection = layoutDirection
                    }
                    scope.placementBlock()
                }
            }
        }
    }
}
