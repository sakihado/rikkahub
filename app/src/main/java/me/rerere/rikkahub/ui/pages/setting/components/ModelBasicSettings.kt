package me.rerere.rikkahub.ui.pages.setting.components

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.configuredWindow
import me.rerere.rikkahub.data.ai.context.inputCapacity
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.ConnectedMultiChoiceButtons
import me.rerere.rikkahub.utils.formatNumber

@Composable
internal fun ModelBasicSettings(model: Model, isEdit: Boolean, onModelChange: (Model) -> Unit) {
    CardGroup {
        formItem {
            OutlinedTextField(
                value = model.modelId,
                onValueChange = { input ->
                    if (!isEdit) {
                        val id = input.trim()
                        onModelChange(model.copy(modelId = id, displayName = id).withRegistryDefaults())
                    }
                },
                label = { Text(stringResource(R.string.setting_provider_page_model_id)) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = {
                    if (!isEdit) Text(stringResource(R.string.setting_provider_page_model_id_placeholder))
                },
                enabled = !isEdit,
            )
        }
        formItem {
            OutlinedTextField(
                value = model.displayName,
                onValueChange = { onModelChange(model.copy(displayName = it)) },
                label = {
                    val name = if (isEdit) R.string.setting_provider_page_model_name
                    else R.string.setting_provider_page_model_display_name
                    Text(stringResource(name))
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = {
                    if (!isEdit) Text(stringResource(R.string.setting_provider_page_model_display_name_placeholder))
                },
            )
        }
        formItem {
            ModelTypeSelector(model.type) { onModelChange(model.copy(type = it)) }
        }
        if (model.type == ModelType.CHAT) {
            formItem {
                ModalitySelector(R.string.setting_provider_page_input_modality, model.inputModalities) {
                    onModelChange(model.copy(inputModalities = it))
                }
            }
            formItem {
                ModalitySelector(R.string.setting_provider_page_output_modality, model.outputModalities) {
                    onModelChange(model.copy(outputModalities = it))
                }
            }
            formItem {
                ModelAbilitySelector(model.abilities) { onModelChange(model.copy(abilities = it)) }
            }
            formItem {
                ModelContextLengthSelector(model.configuredWindow) { value ->
                    onModelChange(model.copy(
                        contextLength = value.takeIf { it > 0 } ?: model.providerContextLength ?: Model.DEFAULT_CONTEXT_LENGTH,
                        contextLengthExplicit = value > 0,
                    ))
                }
                val limits = model.inputCapacity()
                Text(
                    stringResource(R.string.setting_provider_page_effective_limits,
                        limits.window?.formatNumber() ?: "—", limits.providerInputLimit?.formatNumber() ?: "—"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            formItem {
                ModelRequestSizeSelector(model.requestSizeLimitMb) { onModelChange(model.copy(requestSizeLimitMb = it)) }
            }
        }
    }
}

@Composable
private fun ModelTypeSelector(
    selectedType: ModelType,
    onTypeSelected: (ModelType) -> Unit
) {
    Text(
        stringResource(R.string.setting_provider_page_model_type),
        style = MaterialTheme.typography.titleSmallEmphasized
    )
    ConnectedChoiceButtons(
        options = ModelType.entries,
        selected = selectedType,
        onSelect = onTypeSelected,
    ) { type, selected ->
        ConnectedChoiceLabel(
            text = stringResource(
                when (type) {
                    ModelType.CHAT -> R.string.setting_provider_page_chat_model
                    ModelType.EMBEDDING -> R.string.setting_provider_page_embedding_model
                    ModelType.IMAGE -> R.string.setting_provider_page_image_model
                }
            ),
            selected = selected,
        )
    }
}

@Composable
private fun ModalitySelector(
    @StringRes label: Int,
    modalities: List<Modality>,
    onUpdate: (List<Modality>) -> Unit,
) {
    Text(stringResource(label), style = MaterialTheme.typography.titleSmallEmphasized)
    ConnectedMultiChoiceButtons(
        options = Modality.entries,
        selected = modalities,
        onToggle = { modality, checked ->
            onUpdate(if (checked) modalities + modality else modalities - modality)
        },
    ) { modality, selected ->
        ConnectedChoiceLabel(
            text = stringResource(
                when (modality) {
                    Modality.TEXT -> R.string.setting_provider_page_text
                    Modality.IMAGE -> R.string.setting_provider_page_image
                }
            ),
            selected = selected,
            icon = HugeIcons.Tick01,
        )
    }
}

@Composable
private fun ModelAbilitySelector(
    abilities: List<ModelAbility>,
    onUpdateAbilities: (List<ModelAbility>) -> Unit
) {
    Text(
        stringResource(R.string.setting_provider_page_abilities),
        style = MaterialTheme.typography.titleSmallEmphasized
    )
    ConnectedMultiChoiceButtons(
        options = ModelAbility.entries,
        selected = abilities,
        onToggle = { ability, checked ->
            onUpdateAbilities(if (checked) abilities + ability else abilities - ability)
        },
    ) { ability, selected ->
        ConnectedChoiceLabel(
            text = stringResource(
                when (ability) {
                    ModelAbility.TOOL -> R.string.setting_provider_page_tool
                    ModelAbility.REASONING -> R.string.setting_provider_page_reasoning
                }
            ),
            selected = selected,
            icon = HugeIcons.Tick01,
        )
    }
}

// 常见的上下文窗口大小，其余的走自定义输入
private val ContextLengthPresets = listOf(128_000, 200_000, 1_000_000)

@Composable
private fun ModelContextLengthSelector(
    contextLength: Int?,
    onUpdateContextLength: (Int) -> Unit
) {
    var custom by remember { mutableStateOf(contextLength != null && contextLength !in ContextLengthPresets) }
    // 输入过程中允许为空，只有合法的正整数才写回模型
    var customText by remember { mutableStateOf(contextLength?.toString().orEmpty()) }

    Text(
        stringResource(R.string.setting_provider_page_context_length),
        style = MaterialTheme.typography.titleSmallEmphasized
    )
    // null 表示自定义
    ConnectedChoiceButtons(
        options = listOf(0) + ContextLengthPresets + null,
        selected = if (custom) null else contextLength ?: 0,
        onSelect = { preset ->
            custom = preset == null
            if (preset != null) {
                customText = preset.toString()
                onUpdateContextLength(preset)
            }
        },
    ) { preset, selected ->
        ConnectedChoiceLabel(
            text = when (preset) {
                0 -> stringResource(R.string.reasoning_auto)
                null -> stringResource(R.string.setting_provider_page_context_length_custom)
                else -> preset.formatNumber()
            },
            selected = selected,
        )
    }
    AnimatedVisibility(visible = custom) {
        OutlinedTextField(
            value = customText,
            onValueChange = { value ->
                customText = value.filter { it.isDigit() }
                customText.toIntOrNull()?.takeIf { it > 0 }?.let(onUpdateContextLength)
            },
            modifier = Modifier.fillMaxWidth(),
            suffix = { Text("tokens") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            isError = (customText.toIntOrNull() ?: 0) <= 0,
        )
    }
}

// 单次请求体积上限的常用档位（MB），0 表示不限制，其余走自定义输入
private val RequestSizePresets = listOf(0, 20, 32, 50)

@Composable
private fun ModelRequestSizeSelector(
    requestSizeLimitMb: Int,
    onUpdateRequestSizeLimit: (Int) -> Unit
) {
    var custom by remember { mutableStateOf(requestSizeLimitMb > 0 && requestSizeLimitMb !in RequestSizePresets) }
    var customText by remember { mutableStateOf(if (requestSizeLimitMb > 0) requestSizeLimitMb.toString() else "") }

    Text(
        stringResource(R.string.setting_provider_page_request_size_limit),
        style = MaterialTheme.typography.titleSmallEmphasized
    )
    // null 表示自定义
    ConnectedChoiceButtons(
        options = RequestSizePresets + null,
        selected = if (custom) null else requestSizeLimitMb,
        onSelect = { preset ->
            custom = preset == null
            if (preset != null) {
                customText = if (preset == 0) "" else preset.toString()
                onUpdateRequestSizeLimit(preset)
            }
        },
    ) { preset, selected ->
        ConnectedChoiceLabel(
            text = when (preset) {
                null -> stringResource(R.string.setting_provider_page_request_size_custom)
                0 -> stringResource(R.string.setting_provider_page_request_size_unlimited)
                else -> "${preset}MB"
            },
            selected = selected,
        )
    }
    AnimatedVisibility(visible = custom) {
        OutlinedTextField(
            value = customText,
            onValueChange = { value ->
                customText = value.filter { it.isDigit() }
                customText.toIntOrNull()?.takeIf { it > 0 }?.let(onUpdateRequestSizeLimit)
            },
            modifier = Modifier.fillMaxWidth(),
            suffix = { Text("MB") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            isError = (customText.toIntOrNull() ?: 0) <= 0,
        )
    }
}
