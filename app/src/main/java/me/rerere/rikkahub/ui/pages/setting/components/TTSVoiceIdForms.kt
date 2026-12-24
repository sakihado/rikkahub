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
import me.rerere.ui.components.SelectTextField

internal fun CardGroupScope.xAITTSItems(
    setting: TTSProviderSetting.XAI,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("xai-xxx") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://api.x.ai/v1") },
    ) { onValueChange(setting.copy(baseUrl = it)) }

    // Voice ID
    val voices = listOf(
        "eve" to "Eve",
        "ara" to "Ara",
        "rex" to "Rex",
        "sal" to "Sal",
        "leo" to "Leo"
    )

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        TTSVoiceField(setting.voiceId, voices) {
            onValueChange(setting.copy(voiceId = it))
        }
    }

    // Language
    val languages = listOf(
        "auto" to "Auto-detect",
        "en" to "English",
        "zh" to "Chinese (Simplified)",
        "ja" to "Japanese",
        "ko" to "Korean",
        "fr" to "French",
        "de" to "German",
        "es-ES" to "Spanish (Spain)",
        "es-MX" to "Spanish (Mexico)",
        "pt-BR" to "Portuguese (Brazil)",
        "pt-PT" to "Portuguese (Portugal)",
        "it" to "Italian",
        "ru" to "Russian",
        "ar-EG" to "Arabic (Egypt)",
        "hi" to "Hindi",
        "tr" to "Turkish",
        "vi" to "Vietnamese",
        "id" to "Indonesian",
        "bn" to "Bengali"
    )

    formItem(
        headlineContent = { Text("Language") },
    ) {
        SelectTextField(
            value = setting.language,
            options = languages,
            onValueChange = { newLanguage ->
                onValueChange(setting.copy(language = newLanguage))
            },
            onOptionSelected = { (code, _) ->
                onValueChange(setting.copy(language = code))
            },
            optionToString = { (code, displayName) -> "$displayName ($code)" },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

internal fun CardGroupScope.elevenLabsTTSItems(
    setting: TTSProviderSetting.ElevenLabs,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("sk_...") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://api.elevenlabs.io") },
    ) { onValueChange(setting.copy(baseUrl = it)) }

    // Model
    val models = listOf(
        "eleven_multilingual_v2" to "Eleven Multilingual v2",
        "eleven_v3" to "Eleven v3",
        "eleven_flash_v2_5" to "Eleven Flash v2.5"
    )

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_model)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        SelectTextField(
            value = setting.model,
            options = models,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            onOptionSelected = { (modelId, _) ->
                onValueChange(setting.copy(model = modelId))
            },
            optionToString = { (modelId, displayName) -> "$displayName ($modelId)" },
            modifier = Modifier.fillMaxWidth()
        )
    }

    // Voice ID
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        OutlinedTextField(
            value = setting.voiceId,
            onValueChange = { newVoiceId ->
                onValueChange(setting.copy(voiceId = newVoiceId))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("JBFqnCBsd6RMkjVDRZzb") }
        )
    }

    // Stability
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_stability)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_stability_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.stability,
            onValueChange = { newStability ->
                onValueChange(setting.copy(stability = newStability.coerceIn(0f, 1f)))
            },
            modifier = Modifier.fillMaxWidth(),
            label = "0.5",
        )
    }

    // Similarity Boost
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_similarity_boost)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_similarity_boost_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.similarityBoost,
            onValueChange = { newSimilarityBoost ->
                onValueChange(setting.copy(similarityBoost = newSimilarityBoost.coerceIn(0f, 1f)))
            },
            modifier = Modifier.fillMaxWidth(),
            label = "0.75",
        )
    }
}

internal fun CardGroupScope.fishAudioTTSItems(
    setting: TTSProviderSetting.FishAudio,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("https://fish.audio/app/api-keys") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://api.fish.audio") },
    ) { onValueChange(setting.copy(baseUrl = it)) }

    // Model (下拉选择框 + 文本输入框，完全同 ElevenLabs 格式)
    val models = listOf(
        "s2.1-pro" to "S2.1-Pro (推荐)",
        "s2.1-pro-free" to "S2.1-Pro Free (免费)",
        "s2-pro" to "S2-Pro",
        "s1" to "S1"
    )

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_model)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_model_description)) }
    ) {
        SelectTextField(
            value = setting.model,
            options = models,
            onValueChange = { newModel ->
                onValueChange(setting.copy(model = newModel))
            },
            onOptionSelected = { (modelId, _) ->
                onValueChange(setting.copy(model = modelId))
            },
            optionToString = { (modelId, displayName) -> "$displayName ($modelId)" },
            modifier = Modifier.fillMaxWidth()
        )
    }

    // Voice ID (reference_id)
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice_id)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_id_description)) }
    ) {
        OutlinedTextField(
            value = setting.referenceId,
            onValueChange = { newReferenceId ->
                onValueChange(setting.copy(referenceId = newReferenceId))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("802e3bc2b27e49c2995d23ef70e6ac89") }
        )
    }

    // Temperature
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_temperature)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_temperature_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.temperature,
            onValueChange = { newTemperature ->
                onValueChange(setting.copy(temperature = newTemperature.coerceIn(0f, 1f)))
            },
            modifier = Modifier.fillMaxWidth(),
            label = "0.7",
        )
    }

    // Speed
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_speed)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_fish_audio_speed_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.speed,
            onValueChange = { newSpeed ->
                onValueChange(setting.copy(speed = newSpeed.coerceIn(0.5f, 2f)))
            },
            modifier = Modifier.fillMaxWidth(),
            label = "1.0",
        )
    }
}

internal fun CardGroupScope.deepSeekTTSItems(
    setting: TTSProviderSetting.DeepSeek,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("sk-...") },
        description = { Text("DeepSeek 开放平台的 API Key") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://api.deepseek.com") },
        description = { Text("请求地址为 {Base URL}/v1/tools/tts") },
    ) { onValueChange(setting.copy(baseUrl = it)) }

    val voices = listOf(
        "stella" to "Stella（女声）",
        "tide" to "Tide（男声）",
    )
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text("语种根据文本自动识别，不支持调节语速") }
    ) {
        TTSVoiceField(setting.voiceId, voices) {
            onValueChange(setting.copy(voiceId = it))
        }
    }
}
