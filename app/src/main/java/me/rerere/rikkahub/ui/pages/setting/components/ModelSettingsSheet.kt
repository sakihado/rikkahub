package me.rerere.rikkahub.ui.pages.setting.components

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.withoutModels
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.PagerTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomBodies
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomHeaders
import me.rerere.rikkahub.ui.theme.CustomColors

private enum class ModelFormTab(
    override val icon: ImageVector,
    @param:StringRes private val labelRes: Int,
) : PagerTab {
    BASIC(HugeIcons.Package01, R.string.setting_provider_page_basic_settings),
    ADVANCED(HugeIcons.Settings03, R.string.setting_provider_page_advanced_settings),
    BUILT_IN_TOOLS(HugeIcons.Tools, R.string.setting_page_built_in_tools);

    override val label: String
        @Composable get() = stringResource(labelRes)
}

@Composable
internal fun ModelSettingsSheet(
    initial: Model,
    isEdit: Boolean,
    parentProvider: ProviderSetting,
    onDismiss: () -> Unit,
    onConfirm: (Model) -> Unit,
) {
    var model by remember(initial.id) { mutableStateOf(initial) }
    var overrideDraft by remember(initial.id) { mutableStateOf<ProviderSetting?>(null) }
    val pager = rememberPagerState { ModelFormTab.entries.size }
    fun back() {
        if (overrideDraft != null) overrideDraft = null else onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        sheetGesturesEnabled = false,
        properties = ModalBottomSheetProperties(shouldDismissOnClickOutside = overrideDraft == null),
        containerColor = CustomColors.topBarColors.containerColor,
        dragHandle = null,
    ) {
        val draft = overrideDraft
        BackHandler(enabled = draft != null) { overrideDraft = null }
        Column(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.95f).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::back) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
                }
                val title = when {
                    draft != null -> R.string.setting_provider_page_configure_provider_override
                    isEdit -> R.string.setting_provider_page_edit_model
                    else -> R.string.setting_provider_page_add_model
                }
                Text(stringResource(title), style = MaterialTheme.typography.titleMediumEmphasized)
            }
            // 在同一张面板内切换；覆盖草稿只在保存后写回模型，模型仍须单独确认。
            if (draft != null) {
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    ProviderConfigure(provider = draft, allowTypeSwitch = true, onEdit = { overrideDraft = it })
                }
            } else {
                PagerTabs(pagerState = pager, tabs = ModelFormTab.entries)
                HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().weight(1f)) { page ->
                    ModelSettingsForm(
                        tab = ModelFormTab.entries[page],
                        model = model,
                        onModelChange = { model = it },
                        isEdit = isEdit,
                        parentProvider = parentProvider,
                        onEditOverride = { overrideDraft = it },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = ::back) { Text(stringResource(R.string.cancel)) }
                Button(
                    enabled = draft != null || ((isEdit || model.modelId.isNotBlank()) && model.displayName.isNotBlank()),
                    onClick = {
                        if (draft != null) {
                            model = model.copy(providerOverwrite = draft.withoutModels().copyProvider(name = draft.name.trim()))
                            overrideDraft = null
                        } else {
                            onConfirm(model.copy(displayName = model.displayName.trim()))
                        }
                    },
                ) {
                    val action = when {
                        draft != null -> R.string.setting_provider_page_save
                        isEdit -> R.string.confirm
                        else -> R.string.setting_provider_page_add
                    }
                    Text(stringResource(action))
                }
            }
        }
    }
}

@Composable
private fun ModelSettingsForm(
    tab: ModelFormTab,
    model: Model,
    onModelChange: (Model) -> Unit,
    isEdit: Boolean,
    parentProvider: ProviderSetting,
    onEditOverride: (ProviderSetting) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        when (tab) {
            ModelFormTab.BASIC -> ModelBasicSettings(model, isEdit, onModelChange)
            ModelFormTab.ADVANCED -> {
                // 账号凭据不能复制到独立覆盖配置。
                if (parentProvider !is ProviderSetting.Account) {
                    ProviderOverrideSettings(
                        providerOverride = model.providerOverwrite,
                        parentProvider = parentProvider,
                        onEdit = onEditOverride,
                        onRemove = { onModelChange(model.copy(providerOverwrite = null)) },
                    )
                }
                CustomHeaders(
                    headers = model.customHeaders,
                    onUpdate = { headers ->
                        onModelChange(model.copy(customHeaders = headers))
                    }
                )

                CustomBodies(
                    customBodies = model.customBodies,
                    onUpdate = { bodies ->
                        onModelChange(model.copy(customBodies = bodies))
                    }
                )
            }
            ModelFormTab.BUILT_IN_TOOLS -> {
                val tools = model.tools - BuiltInTools.Search
                CardGroup(title = { Text("默认联网搜索") }) {
                    SearchDefault.entries.forEach { mode ->
                        item(
                            onClick = { onModelChange(model.copy(tools = tools, searchDefault = mode)) },
                            trailingContent = { RadioButton(selected = mode == model.searchDefault, onClick = null) },
                        ) {
                            Text(when (mode) {
                                SearchDefault.PRESET -> "跟随预设"
                                SearchDefault.OFF -> stringResource(R.string.search_picker_status_off)
                                SearchDefault.EXTERNAL -> stringResource(R.string.search_picker_local_title)
                                SearchDefault.BUILT_IN -> stringResource(R.string.search_picker_model_title)
                            })
                        }
                    }
                }
                BuiltInToolsSettings(tools) { onModelChange(model.copy(tools = it)) }
            }
        }
    }
}

@Composable
private fun ProviderOverrideSettings(
    providerOverride: ProviderSetting?,
    parentProvider: ProviderSetting,
    onEdit: (ProviderSetting) -> Unit,
    onRemove: () -> Unit,
) {
    CardGroup(title = { Text(stringResource(R.string.setting_provider_page_provider_override)) }) {
        item(
            onClick = {
                // 不复制模型列表，避免覆盖配置递归引用父模型。
                onEdit(
                    providerOverride ?: parentProvider.copyProvider(
                        id = Uuid.random(), builtIn = false, models = emptyList(),
                    )
                )
            },
            leadingContent = {
                if (providerOverride != null) AutoAIIcon(providerOverride.name, Modifier.size(24.dp))
                else Icon(HugeIcons.Add01, null)
            },
            supportingContent = { Text(stringResource(R.string.setting_provider_page_provider_override_desc)) },
            trailingContent = providerOverride?.let {
                {
                    IconButton(onClick = onRemove) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.setting_provider_page_remove_provider_override))
                    }
                }
            },
        ) { Text(providerOverride?.name ?: stringResource(R.string.setting_provider_page_add_provider_override)) }
    }
}

@Composable
private fun BuiltInToolsSettings(
    tools: Set<BuiltInTools>,
    onUpdateTools: (Set<BuiltInTools>) -> Unit
) {
    Text(
        text = stringResource(R.string.setting_page_built_in_tools_desc),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    val availableTools = listOf(
        BuiltInTools.UrlContext to Pair(
            stringResource(R.string.setting_page_built_in_tools_url_context),
            stringResource(R.string.setting_page_built_in_tools_url_context_desc)
        ),
        BuiltInTools.ImageGeneration to Pair(
            stringResource(R.string.setting_page_built_in_tools_image_generation),
            stringResource(R.string.setting_page_built_in_tools_image_generation_desc)
        )
    )

    CardGroup {
        availableTools.forEach { (tool, info) ->
            switchItem(
                checked = tool in tools,
                onCheckedChange = { enabled -> onUpdateTools(if (enabled) tools + tool else tools - tool) },
                supportingContent = { Text(info.second) },
            ) { Text(info.first) }
        }
    }
}
