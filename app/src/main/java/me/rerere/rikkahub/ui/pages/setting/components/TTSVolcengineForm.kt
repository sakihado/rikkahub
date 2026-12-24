package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.ui.components.OutlinedNumberInput

internal fun CardGroupScope.volcengineTTSItems(
    setting: TTSProviderSetting.Volcengine,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        description = { Text("请填写豆包语音控制台的 API Key，不是火山方舟控制台的 API Key。") },
    ) { onValueChange(setting.copy(apiKey = it)) }
    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://openspeech.bytedance.com") },
        description = null,
    ) { onValueChange(setting.copy(baseUrl = it)) }
    formItem(
        headlineContent = { Text("资源 ID") },
        supportingContent = { Text("需与已开通的服务和音色匹配，默认 seed-tts-2.0。") }
    ) {
        OutlinedTextField(
            value = setting.resourceId,
            onValueChange = { onValueChange(setting.copy(resourceId = it)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    formItem(
        headlineContent = { Text("音色 ID") },
        supportingContent = { Text("填写控制台中的音色 ID，默认使用 VV 音色。") }
    ) {
        OutlinedTextField(
            value = setting.speaker,
            onValueChange = { onValueChange(setting.copy(speaker = it)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_speed)) },
        supportingContent = { Text("范围 -50～100，0 为正常语速，-50 为半速，100 为两倍速。") }
    ) {
        OutlinedNumberInput(
            value = setting.speechRate,
            onValueChange = { onValueChange(setting.copy(speechRate = it.coerceIn(-50, 100))) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
