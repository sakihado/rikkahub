package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.data.ai.context.inputCapacity
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Layers01
import me.rerere.hugeicons.stroke.Repeat
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.text.NumberFormat
import java.time.Duration

/**
 * 显示消息的技术统计信息（如 token 使用量），点击查看详情
 *
 * 多轮工具调用时 usage 是各步累计值，行内只显示最后一次请求的上下文占用，累计值放在详情里。
 */
@Composable
internal fun ChatMessageNerdLine(
    message: UIMessage,
    snapshot: InlineUsage?,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
) {
    val settings = LocalSettings.current
    val usage = message.usage
    if (!settings.displaySetting.showTokenUsage || (usage == null && snapshot == null)) return

    val stats = remember(message) { usage?.let { message.nerdStats(it) } }
    // 仅行内沿用已提交的有效值，步数和详情始终读取当前消息。
    val steps = message.stepCount ?: 1
    val tps = if (snapshot != null) snapshot.tps else stats?.tps
    val lastUsage = snapshot?.lastUsage ?: stats?.lastUsage
    // 消息里的模型快照不带上下文窗口，只能从设置里按 ID 找；模型被删了就不显示窗口大小
    val contextLength = remember(settings.providers, message.modelId) {
        settings.findModelById(message.modelId)?.inputCapacity()?.window?.takeIf { it > 0 }
    }
    var showDetails by rememberSaveable { mutableStateOf(false) }

    ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = color)) {
        CompositionLocalProvider(LocalContentColor provides color) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = stats != null) { showDetails = true }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                if (steps > 1) {
                    StatsItem(
                        icon = { StatsIcon(HugeIcons.Repeat, stringResource(R.string.chat_message_usage_step_count)) },
                        content = { Text(text = stringResource(R.string.chat_message_usage_steps, steps)) }
                    )
                }
                if (tps != null) {
                    StatsItem(
                        icon = { StatsIcon(HugeIcons.Zap, stringResource(R.string.chat_message_usage_speed)) },
                        content = { Text(text = "${tps.toFixed(1)} tok/s") }
                    )
                }
                if (lastUsage != null) StatsItem(
                    icon = { StatsIcon(HugeIcons.Layers01, stringResource(R.string.chat_message_usage_context)) },
                    content = {
                        Text(text = stringResource(R.string.chat_message_usage_context_short, (lastUsage.promptTokens + lastUsage.completionTokens).formatNumber()))
                        val cached = lastUsage.cachedTokens
                        if (cached > 0) {
                            Text(text = stringResource(R.string.chat_message_usage_cached_short, cached.formatNumber()))
                        }
                    }
                )
            }
        }
    }

    if (showDetails && stats != null) {
        UsageSheet(
            stats = stats,
            contextLength = contextLength,
            onDismiss = { showDetails = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UsageSheet(
    stats: NerdStats,
    contextLength: Int?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_message_usage_title),
                style = MaterialTheme.typography.titleMedium,
            )
            CardGroup {
                stats.lastUsage?.let { contextUsageItem(lastUsage = it, contextLength = contextLength) }
                val total = stats.total
                if (stats.steps > 1 || stats.lastUsage == null) {
                    usageItem(R.string.chat_message_usage_step_count, stats.steps.toString())
                    usageItem(R.string.chat_message_usage_total_input, total.promptTokens.takeIf { it > 0 || total.details?.input == 0 }?.exact() ?: "—")
                    if (total.cachedTokens > 0) usageItem(R.string.chat_message_usage_total_cached, total.cachedTokens.exact())
                    usageItem(R.string.chat_message_usage_total_output, total.completionTokens.takeIf { it > 0 || total.details?.output == 0 }?.exact() ?: "—")
                }
                if (stats.tps != null) usageItem(R.string.chat_message_usage_speed, "${stats.tps.toFixed(1)} tok/s")
                if (stats.durationMillis != null) {
                    usageItem(R.string.chat_message_usage_duration, "${(stats.durationMillis / 1000f).toFixed(1)}s")
                }
            }
        }
    }
}

private fun CardGroupScope.usageItem(@StringRes label: Int, value: String) = item(
    trailingContent = { UsageValue(value) },
    headlineContent = { Text(stringResource(label)) },
)

@Composable
private fun UsageValue(text: String, color: Color = Color.Unspecified) {
    Text(
        text = text,
        color = color,
        // 等宽数字，各行的数值对得齐
        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
    )
}

private data class UsageSegment(val label: String, val tokens: Int, val color: Color)

/**
 * 最后一次请求的上下文占用：缓存命中、未命中的输入、输出依次排开，剩下的是窗口里的空余
 */
private fun CardGroupScope.contextUsageItem(
    lastUsage: TokenUsage,
    contextLength: Int?,
) {
    val contextTokens = lastUsage.promptTokens + lastUsage.completionTokens
    formItem(
        headlineContent = { Text(stringResource(R.string.chat_message_usage_context)) },
        trailingContent = {
            if (contextLength != null) {
                val fraction = contextTokens.toFloat() / contextLength
                UsageValue(
                    text = "${contextTokens.formatNumber()} / ${contextLength.formatNumber()} · ${(fraction * 100).toFixed(0)}%",
                    color = if (fraction >= 0.9f) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
            } else {
                UsageValue(contextTokens.exact())
            }
        },
    ) {
        ContextUsageBar(lastUsage = lastUsage, contextLength = contextLength)
    }
}

@Composable
private fun ContextUsageBar(
    lastUsage: TokenUsage,
    contextLength: Int?,
) {
    val colorScheme = MaterialTheme.colorScheme
    val segments = listOf(
        UsageSegment(stringResource(R.string.chat_message_usage_cached), lastUsage.cachedTokens, colorScheme.primary),
        UsageSegment(
            stringResource(R.string.chat_message_usage_input),
            (lastUsage.promptTokens - lastUsage.cachedTokens).coerceAtLeast(0),
            colorScheme.primary.copy(alpha = 0.45f),
        ),
        UsageSegment(stringResource(R.string.chat_message_usage_output), lastUsage.completionTokens, colorScheme.tertiary),
    ).filter { it.tokens > 0 }
    val contextTokens = lastUsage.promptTokens + lastUsage.completionTokens
    // 窗口未知或已经超出时，占用本身铺满整条
    val capacity = maxOf(contextLength ?: 0, contextTokens, 1)
    val hasFreeSpace = capacity > contextTokens
    val trackColor = colorScheme.surfaceContainerHighest

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
        ) {
            val gap = 2.dp.toPx()
            val radius = CornerRadius(size.height / 2)
            // 每段之间留出间隔；还有空余时最后一段和空余之间也要留
            val gaps = if (hasFreeSpace) segments.size else segments.size - 1
            val available = size.width - gap * gaps
            var x = 0f
            segments.forEach { segment ->
                if (x >= size.width) return@forEach
                // 太小的段至少画成一个圆点，不然看不出来
                val width = (segment.tokens.toFloat() / capacity * available).coerceAtLeast(size.height)
                drawRoundRect(
                    color = segment.color,
                    topLeft = Offset(x, 0f),
                    size = Size(width.coerceAtMost(size.width - x), size.height),
                    cornerRadius = radius,
                )
                x += width + gap
            }
            if (hasFreeSpace && x < size.width) {
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(x, 0f),
                    size = Size(size.width - x, size.height),
                    cornerRadius = radius,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            segments.forEach { segment ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(segment.color, CircleShape)
                    )
                    Text(
                        text = "${segment.label} ${segment.tokens.exact()}",
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsIcon(imageVector: ImageVector, contentDescription: String) {
    Icon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        modifier = Modifier.size(12.dp)
    )
}

@Composable
fun StatsItem(
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        icon()
        content()
    }
}

internal data class InlineUsage(val step: Int, val lastUsage: TokenUsage, val tps: Float?, val segmentStart: Int? = null)

/** 只传已提交消息。累计用量一旦缺步就不再能算均速，但后续完整请求仍可更新上下文和缓存。 */
internal fun UIMessage.inlineUsage(previous: InlineUsage?): InlineUsage? {
    val step = stepCount ?: return null
    val segment = executionSegmentAt(outputStart)?.start
    if (segment == null && executionSegments.isNotEmpty()) return null
    val prior = previous?.takeIf { it.step <= step && it.segmentStart == segment }
    val stats = nerdStats(usage ?: return prior)
    val last = stats.lastUsage ?: return prior
    return InlineUsage(step, last, stats.tps ?: prior?.tps, segment)
}

private data class NerdStats(
    val total: TokenUsage,
    val lastUsage: TokenUsage?,
    val steps: Int,
    val durationMillis: Long?,
    val tps: Float?,
)

private fun UIMessage.nerdStats(usage: TokenUsage): NerdStats {
    val last = lastRequestUsage()
    // 旧消息没有记录生成耗时，退回用创建到完成的总时长估算
    val durationMillis = finishedAt?.let { finishedAt ->
        generationTimeMs ?: Duration.between(
            createdAt.toJavaLocalDateTime(),
            finishedAt.toJavaLocalDateTime()
        ).toMillis()
    }?.takeIf { it > 0 }
    return NerdStats(
        total = usage,
        lastUsage = last,
        steps = stepCount ?: 1,
        durationMillis = durationMillis,
        tps = durationMillis?.takeIf { !usage.partial && usage.completionTokens > 0 }
            ?.let { usage.completionTokens.toFloat() / it * 1000 },
    )
}

private fun Int.exact(): String = NumberFormat.getIntegerInstance().format(this)
