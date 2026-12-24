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

internal fun CardGroupScope.openAITTSItems(
    setting: TTSProviderSetting.OpenAI,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text(stringResource(R.string.setting_tts_page_api_key_placeholder_openai)) },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(setting.baseUrl) { onValueChange(setting.copy(baseUrl = it)) }

    ttsModelItem(
        setting.model,
        placeholder = { Text(stringResource(R.string.setting_tts_page_model_placeholder_openai)) },
    ) { onValueChange(setting.copy(model = it)) }

    // Voice
    val voices = listOf("alloy", "echo", "fable", "onyx", "nova", "shimmer")

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        TTSVoiceField(setting.voice, voices.map { it to it }) {
            onValueChange(setting.copy(voice = it))
        }
    }
}

internal fun CardGroupScope.miMoTTSItems(
    setting: TTSProviderSetting.MiMo,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // MiMo 配置均为自由输入 默认值只是占位
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("mimo-xxx") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(
        setting.baseUrl,
        placeholder = { Text("https://api.xiaomimimo.com/v1") },
    ) { onValueChange(setting.copy(baseUrl = it)) }

    ttsModelItem(
        setting.model,
        placeholder = { Text("mimo-v2-tts") },
    ) { onValueChange(setting.copy(model = it)) }

    // Voice
    val voices = listOf(
        "mimo_default",
        "冰糖",
        "茉莉",
        "苏打",
        "白桦",
        "Mia",
        "Chloe",
        "Milo",
        "Dean"
    )

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        TTSVoiceField(setting.voice, voices.map { it to it }, placeholder = { Text("mimo_default") }) {
            onValueChange(setting.copy(voice = it))
        }
    }
}

internal fun CardGroupScope.miniMaxTTSItems(
    setting: TTSProviderSetting.MiniMax,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(setting.apiKey) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(setting.baseUrl) { onValueChange(setting.copy(baseUrl = it)) }

    ttsModelItem(
        setting.model,
        placeholder = { Text("speech-2.8-hd") },
    ) { onValueChange(setting.copy(model = it)) }

    // Voice ID
    val voiceIds = listOf(
        "male-qn-qingse",
        "male-qn-jingying",
        "male-qn-badao",
        "male-qn-daxuesheng",
        "female-shaonv",
        "female-yujie",
        "female-chengshu",
        "female-tianmei",
        "audiobook_male_1",
        "audiobook_female_1",
        "cartoon_pig"
    )

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice_id)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_id_description)) }
    ) {
        TTSVoiceField(setting.voiceId, voiceIds.map { it to it }) {
            onValueChange(setting.copy(voiceId = it))
        }
    }

    // Speed
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_speed)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_speed_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.speed,
            onValueChange = { newSpeed ->
                if (newSpeed in 0.25f..4.0f) {
                    onValueChange(setting.copy(speed = newSpeed))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_speed)
        )
    }
}

internal fun CardGroupScope.geminiTTSItems(
    setting: TTSProviderSetting.Gemini,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text(stringResource(R.string.setting_tts_page_api_key_placeholder_gemini)) },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(setting.baseUrl) { onValueChange(setting.copy(baseUrl = it)) }

    ttsModelItem(
        setting.model,
        placeholder = { Text(stringResource(R.string.setting_tts_page_model_placeholder_gemini)) },
    ) { onValueChange(setting.copy(model = it)) }

    // Voice Name
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice_name)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_name_description)) }
    ) {
        OutlinedTextField(
            value = setting.voiceName,
            onValueChange = { newVoiceName ->
                onValueChange(setting.copy(voiceName = newVoiceName))
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.setting_tts_page_voice_name_placeholder)) }
        )
    }
}

internal fun CardGroupScope.systemTTSItems(
    setting: TTSProviderSetting.SystemTTS,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    // Speech Rate
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_speech_rate)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_speech_rate_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.speechRate,
            onValueChange = { newRate ->
                if (newRate in 0.1f..3.0f) {
                    onValueChange(setting.copy(speechRate = newRate))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_speech_rate)
        )
    }

    // Pitch
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_pitch)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_pitch_description)) }
    ) {
        OutlinedNumberInput(
            value = setting.pitch,
            onValueChange = { newPitch ->
                if (newPitch in 0.1f..2.0f) {
                    onValueChange(setting.copy(pitch = newPitch))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.setting_tts_page_pitch)
        )
    }
}

internal fun CardGroupScope.groqTTSItems(
    setting: TTSProviderSetting.Groq,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    ttsApiKeyItem(
        setting.apiKey,
        placeholder = { Text("gsk_xxx") },
    ) { onValueChange(setting.copy(apiKey = it)) }

    ttsBaseUrlItem(setting.baseUrl) { onValueChange(setting.copy(baseUrl = it)) }

    ttsModelItem(
        setting.model,
        placeholder = { Text("canopylabs/orpheus-v1-english") },
    ) { onValueChange(setting.copy(model = it)) }

    // Voice
    val voices = listOf("austin", "natalie", "kailin")

    formItem(
        headlineContent = { Text(stringResource(R.string.setting_tts_page_voice)) },
        supportingContent = { Text(stringResource(R.string.setting_tts_page_voice_description)) }
    ) {
        TTSVoiceField(setting.voice, voices.map { it to it }) {
            onValueChange(setting.copy(voice = it))
        }
    }
}
