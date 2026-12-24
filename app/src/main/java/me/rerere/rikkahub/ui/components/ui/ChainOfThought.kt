package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle

/**
 * 以轻量进度行 + 底色阶差展示 Agent 思考与工具执行轨迹。
 *
 * - 步骤较多时自动折叠，仅展示尾部步骤（含待用户审批/回答步骤）。
 * - 卡片模式使用无描边的 [Surface] 底色阶差（`surfaceContainerLow`）承载紧凑进度轨迹；
 *   文本模式直接平铺在消息流中。
 */
@Composable
fun <T> ChainOfThought(
    modifier: Modifier = Modifier,
    cardColors: CardColors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ),
    steps: List<T>,
    expanded: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
    collapsedVisibleCount: Int = 2,
    collapsedAdaptiveWidth: Boolean = false,
    style: ChainOfThoughtStyle = ChainOfThoughtStyle.CARD,
    collapsedSummary: (@Composable () -> Unit)? = null,
    content: @Composable ChainOfThoughtScope.(T) -> Unit,
) {
    val canCollapse = steps.size > collapsedVisibleCount
    val visibleSteps = if (expanded || !canCollapse) {
        steps
    } else {
        steps.takeLast(collapsedVisibleCount)
    }
    val summary = collapsedSummary.takeIf { style == ChainOfThoughtStyle.TEXT }

    val body: @Composable () -> Unit = {
        if (summary != null) {
            ChainOfThoughtSummaryHeader(
                expanded = expanded,
                onClick = if (canCollapse) ({ onExpandedChange(!expanded) }) else null,
                summary = summary,
            )
        } else if (canCollapse) {
            ChainOfThoughtCollapseControl(
                expanded = expanded,
                hiddenCount = steps.size - collapsedVisibleCount,
                fillMaxWidth = style == ChainOfThoughtStyle.TEXT || expanded || !collapsedAdaptiveWidth,
                iconColumnWidth = style.iconColumnWidth,
                onClick = { onExpandedChange(!expanded) },
            )
        }

        val lineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        val stepList: @Composable (List<T>) -> Unit = { items ->
            Column {
                items.fastForEachIndexed { index, step ->
                    val isFirst = index == 0
                    val isLast = index == items.lastIndex
                    val scope = remember(isFirst, isLast, lineColor, style) {
                        ChainOfThoughtScopeImpl(
                            isFirst = isFirst,
                            isLast = isLast,
                            lineColor = lineColor,
                            style = style,
                        )
                    }
                    scope.content(step)
                }
            }
        }

        when (style) {
            ChainOfThoughtStyle.CARD -> stepList(visibleSteps)
            ChainOfThoughtStyle.TEXT -> {
                val hiddenSteps = if (canCollapse) steps.dropLast(collapsedVisibleCount) else emptyList()
                val pinnedSteps = if (canCollapse) steps.takeLast(collapsedVisibleCount) else steps
                AnimatedVisibility(
                    visible = expanded && hiddenSteps.isNotEmpty(),
                    enter = expandVertically(
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        expandFrom = Alignment.Top,
                    ) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                    exit = shrinkVertically(
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        shrinkTowards = Alignment.Top,
                    ) + fadeOut(MaterialTheme.motionScheme.defaultEffectsSpec()),
                ) {
                    stepList(hiddenSteps)
                }
                stepList(pinnedSteps)
            }
        }
    }

    when (style) {
        ChainOfThoughtStyle.CARD -> Surface(
            modifier = modifier,
            color = cardColors.containerColor,
            contentColor = cardColors.contentColor,
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .animateContentSize(
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    ),
            ) {
                body()
            }
        }

        ChainOfThoughtStyle.TEXT -> Column(modifier = modifier) {
            body()
        }
    }
}

private val ChainOfThoughtStyle.iconColumnWidth: Dp
    get() = 20.dp

@Composable
private fun ChainOfThoughtSummaryHeader(
    expanded: Boolean,
    onClick: (() -> Unit)?,
    summary: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 4.dp, horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f, fill = false)) {
            summary()
        }
        if (onClick != null) {
            RotatingChevron(expanded = expanded)
        }
    }
}

@Composable
private fun RotatingChevron(expanded: Boolean) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    Icon(
        imageVector = HugeIcons.ArrowRight01,
        contentDescription = null,
        modifier = Modifier
            .size(14.dp)
            .rotate(rotation),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChainOfThoughtCollapseControl(
    expanded: Boolean,
    hiddenCount: Int,
    fillMaxWidth: Boolean,
    iconColumnWidth: Dp,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.width(iconColumnWidth),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            modifier = Modifier.padding(start = 8.dp),
            text = if (expanded) {
                stringResource(R.string.chain_of_thought_collapse)
            } else {
                stringResource(R.string.chain_of_thought_show_more_steps, hiddenCount)
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

interface ChainOfThoughtScope {
    val style: ChainOfThoughtStyle

    @Composable
    fun ControlledChainOfThoughtStep(
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        icon: (@Composable () -> Unit)? = null,
        label: (@Composable () -> Unit),
        extra: (@Composable () -> Unit)? = null,
        onClick: (() -> Unit)? = null,
        collapsedAdaptiveWidth: Boolean = false,
        contentVisible: Boolean = expanded,
        highlighted: Boolean = false,
        content: (@Composable () -> Unit)? = null,
    )
}

val ChainOfThoughtScope.stepLabelTextStyle: TextStyle
    @Composable get() = when (style) {
        ChainOfThoughtStyle.CARD -> MaterialTheme.typography.labelLarge
        ChainOfThoughtStyle.TEXT -> MaterialTheme.typography.bodyMedium
    }

val ChainOfThoughtScope.stepLabelMaxLines: Int
    get() = 1

@Composable
fun ChainOfThoughtScope.stepLabelColor(failed: Boolean = false): Color {
    if (failed) return MaterialTheme.colorScheme.error
    return when (style) {
        ChainOfThoughtStyle.CARD -> MaterialTheme.colorScheme.onSurface
        ChainOfThoughtStyle.TEXT -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
fun ChainOfThoughtScope.stepIconTint(
    cardTint: Color = LocalContentColor.current.copy(alpha = 0.75f),
    failed: Boolean = false,
): Color {
    if (failed) return MaterialTheme.colorScheme.error
    return when (style) {
        ChainOfThoughtStyle.CARD -> cardTint
        ChainOfThoughtStyle.TEXT -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
fun ChainOfThoughtScope.StepContentBlock(content: @Composable () -> Unit) {
    val blockColor = when (style) {
        ChainOfThoughtStyle.CARD -> MaterialTheme.colorScheme.surfaceContainer
        ChainOfThoughtStyle.TEXT -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(blockColor)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        content()
    }
}

private class ChainOfThoughtScopeImpl(
    private val isFirst: Boolean,
    private val isLast: Boolean,
    private val lineColor: Color,
    override val style: ChainOfThoughtStyle,
) : ChainOfThoughtScope {
    @Composable
    override fun ControlledChainOfThoughtStep(
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        icon: @Composable (() -> Unit)?,
        label: @Composable (() -> Unit),
        extra: @Composable (() -> Unit)?,
        onClick: (() -> Unit)?,
        collapsedAdaptiveWidth: Boolean,
        contentVisible: Boolean,
        highlighted: Boolean,
        content: @Composable (() -> Unit)?,
    ) {
        val stepBody: @Composable () -> Unit = {
            when (style) {
                ChainOfThoughtStyle.CARD -> CardStepContent(
                    icon = icon,
                    label = label,
                    extra = extra,
                    onClick = onClick,
                    collapsedAdaptiveWidth = collapsedAdaptiveWidth,
                    expanded = expanded,
                    onExpandedChange = onExpandedChange,
                    contentVisible = contentVisible,
                    highlighted = highlighted,
                    content = content,
                )

                ChainOfThoughtStyle.TEXT -> TextStepContent(
                    icon = icon,
                    label = label,
                    extra = extra,
                    onClick = onClick,
                    expanded = expanded,
                    onExpandedChange = onExpandedChange,
                    contentVisible = contentVisible,
                    content = content,
                )
            }
        }

        if (highlighted) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    stepBody()
                }
            }
        } else {
            stepBody()
        }
    }

    @Composable
    private fun TextStepContent(
        icon: @Composable (() -> Unit)?,
        label: @Composable (() -> Unit),
        extra: @Composable (() -> Unit)?,
        onClick: (() -> Unit)?,
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        contentVisible: Boolean,
        content: @Composable (() -> Unit)?,
    ) {
        val hasContent = content != null
        val showContent = contentVisible && hasContent
        val iconColumnWidth = style.iconColumnWidth

        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        when {
                            onClick != null -> Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onClick)
                            hasContent -> Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable { onExpandedChange(!expanded) }
                            else -> Modifier
                        }
                    )
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepIconSlot(iconColumnWidth = iconColumnWidth, icon = icon)
                Box(modifier = Modifier.weight(1f, fill = false)) {
                    label()
                }
                extra?.invoke()
                if (onClick != null || hasContent) {
                    RotatingChevron(expanded = onClick == null && expanded)
                }
            }

            AnimatedVisibility(
                visible = showContent,
                enter = expandVertically(
                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    expandFrom = Alignment.Top,
                ) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(
                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(MaterialTheme.motionScheme.defaultEffectsSpec()),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val x = (iconColumnWidth / 2).toPx()
                            drawLine(
                                color = lineColor,
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                        .padding(start = iconColumnWidth + 8.dp, top = 2.dp, bottom = 6.dp),
                ) {
                    content?.invoke()
                }
            }
        }
    }

    @Composable
    private fun CardStepContent(
        icon: @Composable (() -> Unit)?,
        label: @Composable (() -> Unit),
        extra: @Composable (() -> Unit)?,
        onClick: (() -> Unit)?,
        collapsedAdaptiveWidth: Boolean,
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        contentVisible: Boolean,
        highlighted: Boolean,
        content: @Composable (() -> Unit)?,
    ) {
        val hasContent = content != null
        val shouldFillMaxWidth = !collapsedAdaptiveWidth || contentVisible || highlighted
        val iconColumnWidth = style.iconColumnWidth

        Column(
            modifier = Modifier.then(if (shouldFillMaxWidth) Modifier.fillMaxWidth() else Modifier),
        ) {
            Row(
                modifier = Modifier
                    .drawBehind {
                        if (!highlighted) {
                            val x = (iconColumnWidth / 2).toPx()
                            val centerY = size.height / 2
                            val gap = 10.dp.toPx()
                            val strokeWidth = 1.dp.toPx()
                            if (!isFirst) {
                                drawLine(
                                    color = lineColor,
                                    start = Offset(x, 0f),
                                    end = Offset(x, (centerY - gap).coerceAtLeast(0f)),
                                    strokeWidth = strokeWidth,
                                )
                            }
                            if (!isLast || (contentVisible && hasContent)) {
                                drawLine(
                                    color = lineColor,
                                    start = Offset(x, (centerY + gap).coerceAtMost(size.height)),
                                    end = Offset(x, size.height),
                                    strokeWidth = strokeWidth,
                                )
                            }
                        }
                    }
                    .then(if (shouldFillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                    .then(
                        when {
                            onClick != null -> Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onClick)
                            hasContent -> Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable { onExpandedChange(!expanded) }
                            else -> Modifier
                        }
                    )
                    .padding(vertical = 6.dp, horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepIconSlot(iconColumnWidth = iconColumnWidth, icon = icon)
                Box(modifier = Modifier.then(if (shouldFillMaxWidth) Modifier.weight(1f) else Modifier)) {
                    label()
                }
                extra?.invoke()
                when {
                    onClick != null -> Icon(
                        imageVector = HugeIcons.ArrowRight01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    hasContent -> Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (contentVisible && hasContent) {
                Box(
                    modifier = Modifier
                        .then(if (shouldFillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                        .drawBehind {
                            if (!isLast && !highlighted) {
                                val x = (iconColumnWidth / 2).toPx()
                                drawLine(
                                    color = lineColor,
                                    start = Offset(x, 0f),
                                    end = Offset(x, size.height),
                                    strokeWidth = 1.dp.toPx(),
                                )
                            }
                        }
                        .padding(start = iconColumnWidth + 8.dp, top = 2.dp, bottom = 6.dp),
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun StepIconSlot(
    iconColumnWidth: Dp,
    icon: (@Composable () -> Unit)?,
) {
    Box(
        modifier = Modifier.size(iconColumnWidth),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier.size(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
        } else {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant),
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ChainOfThoughtCardPreview() {
    ChainOfThoughtPreviewContent(ChainOfThoughtStyle.CARD)
}

@Preview(showBackground = true)
@Composable
private fun ChainOfThoughtTextPreview() {
    ChainOfThoughtPreviewContent(ChainOfThoughtStyle.TEXT)
}

@Composable
private fun ChainOfThoughtPreviewContent(style: ChainOfThoughtStyle) {
    data class StepData(
        val label: String,
        val icon: ImageVector?,
        val status: String?,
        val hasContent: Boolean = false,
        val hasOnClick: Boolean = false,
        val highlighted: Boolean = false,
    )

    MaterialTheme {
        Scaffold(
            topBar = { TopAppBar(title = { Text("Chain of thought") }) }
        ) { innerPadding ->
            Column(modifier = Modifier.padding(innerPadding)) {
                var expanded by remember(style) { mutableStateOf(false) }
                ChainOfThought(
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    steps = listOf(
                        StepData("Searching the web", HugeIcons.Search01, "3 results", hasContent = true),
                        StepData("Reading documents", HugeIcons.Sparkles, "Completed", hasOnClick = true),
                        StepData("Awaiting approval", HugeIcons.Sparkles, "Pending", hasContent = true, highlighted = true),
                    ),
                    collapsedVisibleCount = if (style == ChainOfThoughtStyle.TEXT) 0 else 2,
                    style = style,
                    collapsedSummary = {
                        Text(
                            text = "Thought for 5s · Used 3 tools",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                ) { step ->
                    var stepExpanded by remember(step.label) { mutableStateOf(step.highlighted) }
                    ControlledChainOfThoughtStep(
                        expanded = stepExpanded,
                        onExpandedChange = { stepExpanded = it },
                        highlighted = step.highlighted,
                        icon = step.icon?.let {
                            {
                                Icon(
                                    imageVector = it,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    tint = stepIconTint(cardTint = MaterialTheme.colorScheme.primary),
                                )
                            }
                        },
                        label = {
                            Text(
                                text = step.label,
                                style = stepLabelTextStyle,
                                color = stepLabelColor(),
                                maxLines = stepLabelMaxLines,
                            )
                        },
                        extra = step.status?.let {
                            {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        onClick = if (step.hasOnClick) ({}) else null,
                        content = if (step.hasContent) {
                            {
                                StepContentBlock {
                                    Text(
                                        text = "Compact tool output preview",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        } else null,
                    )
                }
            }
        }
    }
}
