package me.rerere.rikkahub.ui.pages.quickstart

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Key01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.DEEPSEEK_PROVIDER_ID
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.openUrl

private const val DEEPSEEK_API_KEYS_URL = "https://platform.deepseek.com/api_keys"

@Composable
internal fun QuickStartDeepSeekTab(vm: QuickStartVM) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val context = LocalContext.current

    val deepSeekProvider = settings.providers.find { it.id == DEEPSEEK_PROVIDER_ID } as? ProviderSetting.ApiKey
    val deepSeekReady = deepSeekProvider != null && deepSeekProvider.enabled &&
        deepSeekProvider.apiKey.isNotBlank() && deepSeekProvider.models.isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CardGroup {
            stepItem(
                index = 1,
                title = R.string.quick_start_page_deepseek_api_title,
                description = R.string.quick_start_page_deepseek_api_desc,
                state = if (deepSeekReady) StepState.DONE else StepState.OPTIONAL,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        onClick = { context.openUrl(DEEPSEEK_API_KEYS_URL) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(HugeIcons.Key01, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(stringResource(R.string.quick_start_page_deepseek_get_key), modifier = Modifier.padding(start = 8.dp))
                    }
                    Button(
                        onClick = {
                            navController.navigate(
                                if (deepSeekProvider != null) {
                                    Screen.SettingProviderDetail(DEEPSEEK_PROVIDER_ID.toString())
                                } else {
                                    Screen.SettingProvider
                                }
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.quick_start_page_deepseek_configure))
                    }
                }
            }
        }
    }
}
