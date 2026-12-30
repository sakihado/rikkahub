package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkahub.ui.components.message.ContextLinks
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clean
import me.rerere.rikkahub.R
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.Surface
import kotlin.math.abs
import kotlin.math.roundToInt

private val keepStepsTicks = listOf(1, 2, 4, 8, 12, 16, 20, 24, 32, 40)
private val contextKTicks = listOf(4, 8, 16, 32, 64, 96, 128, 160, 200, 256, 272, 320, 400, 512, 544, 768, 1000)

private val preferenceKTicks = listOf(0) + contextKTicks

@Composable
fun ContextPolicyButton(
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    onUsage: () -> Unit,
    config: ConversationContextPolicy,
    onUpdateConfig: (ConversationAction.Policy) -> Unit,
) {
    var showPicker by remember { mutableStateOf(false) }

    if (showPicker) {
        ContextPolicyPicker(
            config = config,
            onDismissRequest = { showPicker = false },
            onUpdateConfig = onUpdateConfig,
        )
    }

    Surface(
        color = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = if (config.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        modifier = modifier.combinedClickable(onClick = { showPicker = true }, onLongClick = onUsage),
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(HugeIcons.Clean, stringResource(R.string.auto_trim_title))
            }
            if (!onlyIcon) Text(stringResource(R.string.auto_trim_title))
        }
    }
}

@Composable
fun ContextPolicyPicker(
    config: ConversationContextPolicy,
    onDismissRequest: () -> Unit = {},
    onUpdateConfig: (ConversationAction.Policy) -> Unit,
) {
    fun update(field: String, next: ConversationContextPolicy) = onUpdateConfig(ConversationAction.Policy(next, setOf(field)))
    val keepIndex = keepStepsTicks.indexOfNearest(config.keepRecentAgentSteps)
    val contextIndex = preferenceKTicks.indexOfNearest(config.triggerTokens / 1000)

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PickerHeader(
                title = stringResource(R.string.auto_trim_title),
                hint = stringResource(R.string.auto_trim_hint),
                hero = {
                    ContextPolicyHero(
                        enabled = config.enabled,
                        modifier = Modifier.size(64.dp),
                    )
                },
            )

            CardGroup {
                formItem {
                    val modes = listOf(R.string.auto_trim_off, R.string.auto_trim_local, R.string.auto_trim_paid)
                    TrimSlider(
                        title = stringResource(R.string.auto_trim_title), desc = stringResource(R.string.auto_trim_mode_hint),
                        ticks = listOf(0, 1, 2), index = if (!config.enabled) 0 else if (config.canHandoff) 2 else 1,
                        label = { stringResource(modes[it]) },
                        onSelect = { mode ->
                            onUpdateConfig(ConversationAction.Policy(config.copy(enabled = mode != 0, allowHandoff = mode == 2),
                                setOf("enabled", "allowHandoff")))
                        },
                    )
                }
                if (config.enabled) {
                    formItem {
                        TrimSlider(
                            title = stringResource(R.string.auto_trim_context),
                            desc = stringResource(R.string.auto_trim_context_desc),
                            ticks = preferenceKTicks,
                            index = contextIndex,
                            label = {
                                if (it == 0) stringResource(R.string.auto_trim_adaptive)
                                else stringResource(R.string.auto_trim_context_value, it)
                            },
                            onSelect = { update("triggerTokens", config.copy(triggerTokens = it * 1000)) },
                        )
                    }
                    if (config.triggerTokens > 0) {
                        formItem {
                            TrimSlider(
                                title = stringResource(R.string.auto_trim_target), desc = stringResource(R.string.auto_trim_target_hint),
                                ticks = ConversationContextPolicy.targets, index = ConversationContextPolicy.targets.indexOf(config.targetPercent),
                                label = { "$it%" }, onSelect = { update("targetPercent", config.copy(targetPercent = it)) },
                            )
                        }
                        formItem {
                            TrimSlider(
                                title = stringResource(R.string.auto_trim_expand), desc = stringResource(R.string.auto_trim_expand_hint),
                                ticks = ConversationContextPolicy.expansions, index = ConversationContextPolicy.expansions.indexOf(config.expansionPercent),
                                label = { if (it == 0) stringResource(R.string.auto_trim_adaptive) else "$it%" },
                                onSelect = { update("expansionPercent", config.copy(expansionPercent = it)) },
                            )
                        }
                    }
                    if (config.keepRecentAgentSteps > 0) formItem {
                        TrimSlider(
                            title = stringResource(R.string.auto_trim_keep_steps),
                            desc = stringResource(R.string.auto_trim_keep_steps_desc),
                            ticks = keepStepsTicks,
                            index = keepIndex,
                            label = { stringResource(R.string.auto_trim_keep_steps_value, it) },
                            onSelect = { update("keepRecentAgentSteps", config.copy(keepRecentAgentSteps = it)) },
                        )
                    }
                }
                switchItem(
                    checked = config.strictInputTokens != null,
                    onCheckedChange = { enabled ->
                        val limit = config.triggerTokens.takeIf { it > 0 } ?: 64_000
                        update("strictInputTokens", config.copy(strictInputTokens = if (enabled) limit else null))
                    },
                    headlineContent = { Text(stringResource(R.string.context_strict_limit)) },
                )
                config.strictInputTokens?.let { limit ->
                    formItem {
                        TrimSlider(
                            title = stringResource(R.string.context_strict_input),
                            desc = stringResource(R.string.context_strict_desc),
                            ticks = contextKTicks,
                            index = contextKTicks.indexOfNearest(limit / 1000),
                            label = { stringResource(R.string.auto_trim_context_value, it) },
                            onSelect = { update("strictInputTokens", config.copy(strictInputTokens = it * 1000)) },
                        )
                    }
                }
            }
            ContextLinks(onDismissRequest)
        }
    }
}

/** 一个带档位吸附的滑块，风格与思考深度选择器一致 */
@Composable
private fun TrimSlider(
    title: String,
    desc: String,
    ticks: List<Int>,
    index: Int,
    label: @Composable (value: Int) -> String,
    onSelect: (value: Int) -> Unit,
) {
    val sliderState = remember(ticks) {
        SliderState(value = index.toFloat(), trackRange = 0f..ticks.lastIndex.toFloat(), steps = ticks.size - 2)
    }
    val interactionSource = remember { MutableInteractionSource() }

    // 外部值变化（比如切换助手）时同步滑块位置
    LaunchedEffect(index) {
        sliderState.value = index.toFloat()
    }

    val selectedTick = ticks[sliderState.value.roundToInt().coerceIn(0, ticks.lastIndex)]

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmallEmphasized,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = label(selectedTick),
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            text = desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            state = sliderState,
            onValueChange = { sliderState.value = it },
            onValueChangeFinished = {
                val snapped = sliderState.value.roundToInt().coerceIn(0, ticks.lastIndex)
                sliderState.value = snapped.toFloat()
                onSelect(ticks[snapped])
            },
            modifier = Modifier.fillMaxWidth(),
            interactionSource = interactionSource,
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = interactionSource,
                    isVertical = false,
                    thumbSize = DpSize(4.dp, 32.dp),
                )
            },
            track = { state ->
                SliderDefaults.Track(
                    sliderState = state,
                    trackCornerSize = 12.dp,
                    modifier = Modifier.height(24.dp),
                )
            },
        )
    }
}

@Composable
private fun ContextPolicyHero(enabled: Boolean, modifier: Modifier = Modifier) {
    PickerHero(
        shapes = listOf(MaterialShapes.Circle, MaterialShapes.Cookie9Sided),
        index = if (enabled) 1 else 0,
        icon = HugeIcons.Clean,
        containerColor = if (enabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        contentColor = if (enabled) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = modifier,
    )
}

/** 找到最接近的档位下标；旧数据里的值不在档位表上时落到最近的档位 */
private fun List<Int>.indexOfNearest(value: Int): Int {
    val exact = indexOf(value)
    if (exact >= 0) return exact
    var best = 0
    var bestDistance = Int.MAX_VALUE
    forEachIndexed { i, tick ->
        val distance = abs(tick - value)
        if (distance < bestDistance) {
            best = i
            bestDistance = distance
        }
    }
    return best
}
