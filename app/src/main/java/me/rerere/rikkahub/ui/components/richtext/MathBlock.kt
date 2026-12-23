package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.takeOrElse
import me.rerere.bettertext.latex.Latex
import me.rerere.bettertext.latex.LatexSettings
import me.rerere.bettertext.latex.rememberLatexLayout

private val DisplayLatexSettings = LatexSettings(displayMode = true)

/**
 * 块级公式布局策略：
 * - 有界宽度下将 `minWidth` 提升至 `maxWidth`，交由 `horizontalScroll` 透传给 `Latex`，
 *   让短公式在容器内自动居中（含 `\tag` 右对齐）、长公式超出容器宽度时横向滚动；
 * - 无界宽度下（如 `maxIntrinsicWidth` 查询）原样透传，避免借助 `BoxWithConstraints`/`SubcomposeLayout`。
 */
internal val MathBlockMeasurePolicy = MeasurePolicy { measurables, constraints ->
    val childConstraints = if (constraints.hasBoundedWidth) {
        constraints.copy(minWidth = constraints.maxWidth)
    } else {
        constraints
    }
    val placeable = measurables.first().measure(childConstraints)
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(0, 0)
    }
}

/** 块级公式，居中显示，太宽时横向滚动；字号和颜色默认跟随当前文字样式 */
@Composable
fun MathBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified
) {
    val style = LocalTextStyle.current
    val resolvedFontSize = fontSize.takeOrElse { style.fontSize }.takeOrElse { 16.sp }
    val resolvedColor = style.color.takeOrElse { LocalContentColor.current }
    val layout = rememberLatexLayout(latex, DisplayLatexSettings)
    val scrollState = rememberScrollState()

    Layout(
        content = {
            Latex(
                layout = layout,
                modifier = Modifier.horizontalScroll(scrollState),
                fontSize = resolvedFontSize,
                color = resolvedColor,
            )
        },
        modifier = modifier.padding(8.dp),
        measurePolicy = MathBlockMeasurePolicy,
    )
}
