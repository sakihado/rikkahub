package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 针对 BetterText v0.1.6 表格单元格含显示公式（`$$x^2$$`、`\[x^2\]`）的回归验证：
 * 1. 用项目实际 BetterText 解析器确认表格内显示公式确会产生 `MarkdownInline.Math(display = true)`；
 * 2. 验证应用侧 [MathBlockMeasurePolicy] 支持 `maxIntrinsicWidth`（不依赖 `BoxWithConstraints`/`SubcomposeLayout`），
 *    并在有界测量下将 `minWidth` 对齐 `maxWidth` 以保留公式居中与横向滚动语义。
 */
class MarkdownTableMathRegressionTest {

    @Test
    fun `BetterText parser produces display math nodes inside table cells`() {
        val markdown = """
            | Formula | Kind |
            | --- | --- |
            | ${"$$"}x^2${"$$"} | dollar-display |
            | \[a + b\] | bracket-display |
            | prefix ${"$$"}y^2${"$$"} suffix | mixed-display |
            | ${"$"}z^2${"$"} | inline |
        """.trimIndent()

        val doc = parseMarkdown(markdown)
        val table = doc.blocks.single() as MarkdownBlock.Table
        assertEquals(4, table.rows.size)

        val dollarMath = table.rows[0][0].content.filterIsInstance<MarkdownInline.Math>().single()
        assertTrue("Expected display=true for $$ math in table cell", dollarMath.display)
        assertEquals("x^2", dollarMath.formula.trim())

        val bracketMath = table.rows[1][0].content.filterIsInstance<MarkdownInline.Math>().single()
        assertTrue("Expected display=true for \\[ \\] math in table cell", bracketMath.display)
        assertEquals("a + b", bracketMath.formula.trim())

        val mixedMath = table.rows[2][0].content.filterIsInstance<MarkdownInline.Math>().single()
        assertTrue("Expected display=true for mixed $$ math in table cell", mixedMath.display)
        assertEquals("y^2", mixedMath.formula.trim())

        val inlineMath = table.rows[3][0].content.filterIsInstance<MarkdownInline.Math>().single()
        assertFalse("Expected display=false for single $ inline math", inlineMath.display)
        assertEquals("z^2", inlineMath.formula.trim())
    }

    @Test
    fun `MathBlockMeasurePolicy supports intrinsic width and promotes minWidth on bounded measure`() {
        val scope = TestMeasureScope()
        val intrinsicChild = object : IntrinsicMeasurable {
            override val parentData: Any? = null
            override fun minIntrinsicWidth(height: Int): Int = 96
            override fun maxIntrinsicWidth(height: Int): Int = 96
            override fun minIntrinsicHeight(width: Int): Int = 32
            override fun maxIntrinsicHeight(width: Int): Int = 32
        }

        // 无界 intrinsic 查询必须成功返回自然宽度，不能抛 SubcomposeLayout 异常
        val intrinsicWidth = with(MathBlockMeasurePolicy) {
            scope.maxIntrinsicWidth(listOf(intrinsicChild), Constraints.Infinity)
        }
        assertEquals(96, intrinsicWidth)

        // 有界测量下将 minWidth 提升至 maxWidth，确保短公式在容器内居中、长公式按容器宽横向滚动
        var observedBoundedConstraints: Constraints? = null
        val boundedChild = TestMeasurable(width = 96, height = 32) { observedBoundedConstraints = it }
        val boundedResult = with(MathBlockMeasurePolicy) {
            scope.measure(listOf(boundedChild), Constraints(minWidth = 0, maxWidth = 240, minHeight = 0, maxHeight = Constraints.Infinity))
        }
        val bounded = checkNotNull(observedBoundedConstraints)
        assertEquals(240, bounded.minWidth)
        assertEquals(240, bounded.maxWidth)
        assertEquals(240, boundedResult.width)
        assertEquals(32, boundedResult.height)

        // 无界测量下不强设 minWidth
        var observedUnboundedConstraints: Constraints? = null
        val unboundedChild = TestMeasurable(width = 96, height = 32) { observedUnboundedConstraints = it }
        val unboundedResult = with(MathBlockMeasurePolicy) {
            scope.measure(listOf(unboundedChild), Constraints(0, Constraints.Infinity, 0, Constraints.Infinity))
        }
        val unbounded = checkNotNull(observedUnboundedConstraints)
        assertEquals(0, unbounded.minWidth)
        assertFalse(unbounded.hasBoundedWidth)
        assertEquals(96, unboundedResult.width)
    }

    private class TestMeasurable(
        private val width: Int,
        private val height: Int,
        private val onMeasure: (Constraints) -> Unit,
    ) : Measurable {
        override val parentData: Any? = null
        override fun minIntrinsicWidth(height: Int): Int = width
        override fun maxIntrinsicWidth(height: Int): Int = width
        override fun minIntrinsicHeight(width: Int): Int = height
        override fun maxIntrinsicHeight(width: Int): Int = height
        override fun measure(constraints: Constraints): Placeable {
            onMeasure(constraints)
            val w = width.coerceIn(constraints.minWidth, constraints.maxWidth)
            val h = height.coerceIn(constraints.minHeight, constraints.maxHeight)
            return object : Placeable() {
                init {
                    measuredSize = IntSize(w, h)
                }

                override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified
                override fun placeAt(position: IntOffset, zIndex: Float, layerBlock: (GraphicsLayerScope.() -> Unit)?) = Unit
            }
        }
    }

    private class TestMeasureScope : MeasureScope, IntrinsicMeasureScope {
        override val density: Float = 1f
        override val fontScale: Float = 1f
        override val layoutDirection: LayoutDirection = LayoutDirection.Ltr
        override fun layout(
            width: Int,
            height: Int,
            alignmentLines: Map<AlignmentLine, Int>,
            rulers: (androidx.compose.ui.layout.RulerScope.() -> Unit)?,
            placementBlock: Placeable.PlacementScope.() -> Unit,
        ): MeasureResult = object : MeasureResult {
            override val width: Int = width
            override val height: Int = height
            override val alignmentLines: Map<AlignmentLine, Int> = alignmentLines
            override fun placeChildren() = Unit
        }
    }
}
