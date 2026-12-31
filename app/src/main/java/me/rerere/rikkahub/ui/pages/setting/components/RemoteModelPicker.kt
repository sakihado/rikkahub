package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.ai.registry.ModelRegistry
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ai.ModelAbilityTag
import me.rerere.rikkahub.ui.components.ai.ModelModalityTag
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape

/** 提供商远端的可用模型列表，[error] 不为空时 [models] 是上次成功拿到的结果 */
internal data class RemoteModels(
    val models: List<Model> = emptyList(),
    val loading: Boolean = false,
    val error: Throwable? = null,
)

internal fun Model.withRegistryDefaults(): Model = copy(
    inputModalities = ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId),
    outputModalities = ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId),
    // Account-level declarations take precedence over an unrelated model with the same name.
    abilities = if (reasoningCatalog != null) abilities else ModelRegistry.MODEL_ABILITIES.getData(modelId),
)

@Composable
internal fun RemoteModelPicker(
    remoteModels: RemoteModels,
    onRefresh: () -> Unit,
    provider: ProviderSetting,
    onUpdateProvider: (ProviderSetting) -> Unit,
) {
    var showModal by remember { mutableStateOf(false) }
    if (showModal) {
        ModalBottomSheet(
            onDismissRequest = { showModal = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            var filterText by remember { mutableStateOf("") }
            val filteredModels = remember(remoteModels.models, filterText) {
                remoteModels.models.filterByKeywords(filterText)
            }
            val selected = remember(provider.models) {
                provider.models.distinctBy { it.modelId }.associateBy { it.modelId }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .padding(8.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // 标题栏和添加所有按钮
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_avaliable_models),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        modifier = Modifier.weight(1f),
                    )

                    IconButton(
                        onClick = onRefresh,
                        enabled = !remoteModels.loading,
                    ) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.refresh))
                    }

                    val unselectedCount = filteredModels.count { model ->
                        model.modelId !in selected
                    }

                    TextButton(
                        enabled = filteredModels.isNotEmpty(),
                        onClick = {
                            val updated = if (unselectedCount > 0) {
                                provider.models + filteredModels.filterNot { it.modelId in selected }
                                    .map { it.withRegistryDefaults() }
                            } else {
                                val ids = filteredModels.mapTo(hashSetOf()) { it.modelId }
                                provider.models.filterNot { it.modelId in ids }
                            }
                            onUpdateProvider(provider.copyProvider(models = updated))
                        },
                    ) {
                        Text(
                            if (unselectedCount > 0) stringResource(
                                R.string.setting_provider_page_select_all,
                                unselectedCount
                            ) else stringResource(R.string.setting_provider_page_deselect_models)
                        )
                    }
                }

                if (remoteModels.loading) {
                    LinearWavyProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    )
                }

                remoteModels.error?.let { error ->
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                    ) {
                        Text(
                            text = error.message ?: error.javaClass.simpleName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                    contentPadding = PaddingValues(8.dp),
                ) {
                    itemsIndexed(filteredModels) { index, model ->
                        val meta = remember(model) { model.withRegistryDefaults() }
                        // 删除需要本地 UUID，不能用远端同名模型的 UUID。
                        val local = selected[model.modelId]
                        ListItem(
                            modifier = Modifier.clip(cardGroupItemShape(index, filteredModels.size)),
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            leadingContent = { AutoAIIcon(model.modelId, Modifier.size(32.dp)) },
                            headlineContent = { Text(model.modelId, style = MaterialTheme.typography.titleSmallEmphasized) },
                            supportingContent = {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    ModelModalityTag(model = meta)
                                    ModelAbilityTag(model = meta)
                                }
                            },
                            trailingContent = {
                                FilledTonalIconToggleButton(
                                    checked = local != null,
                                    onCheckedChange = {
                                        onUpdateProvider(
                                            if (local == null) provider.addModel(meta) else provider.delModel(local)
                                        )
                                    },
                                ) {
                                    Icon(
                                        if (local != null) HugeIcons.Tick01 else HugeIcons.Add01,
                                        stringResource(if (local != null) R.string.delete else R.string.setting_provider_page_add),
                                    )
                                }
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = filterText,
                    onValueChange = {
                        filterText = it
                    },
                    label = { Text(stringResource(R.string.setting_provider_page_filter_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(stringResource(R.string.setting_provider_page_filter_example))
                    },
                )
            }
        }
    }
    BadgedBox(
        badge = {
            if (remoteModels.models.isNotEmpty()) {
                Badge {
                    Text(remoteModels.models.size.toString())
                }
            }
        }
    ) {
        IconButton(
            onClick = {
                showModal = true
            }
        ) {
            Icon(HugeIcons.Package01, stringResource(R.string.setting_provider_page_avaliable_models))
        }
    }
}
