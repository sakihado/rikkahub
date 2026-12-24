package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.reflect.KClass
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.ui.components.SelectTextField

@Composable
fun TTSProviderConfigure(
    setting: TTSProviderSetting,
    modifier: Modifier = Modifier,
    onValueChange: (TTSProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.verticalScroll(rememberScrollState())
    ) {
        CardGroup {
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_tts_page_provider_type)) },
                supportingContent = { Text(stringResource(R.string.setting_tts_page_provider_type_description)) },
            ) {
                SelectTextField(
                    value = ttsTypeLabel(setting::class),
                    options = TTSProviderSetting.Types,
                    readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    optionToString = { ttsTypeLabel(it) },
                    onOptionSelected = { type ->
                        if (type != setting::class) onValueChange(setting.changeEngine(type))
                    },
                )
            }

            // Name
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_tts_page_name)) },
                supportingContent = { Text(stringResource(R.string.setting_tts_page_name_description)) }
            ) {
                OutlinedTextField(
                    value = setting.name,
                    onValueChange = { newName ->
                        onValueChange(setting.copyProvider(name = newName))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.setting_tts_page_name_placeholder)) }
                )
            }
        }

        key(setting.id, setting::class) {
            CardGroup {
                when (setting) {
                    is TTSProviderSetting.OpenAI -> openAITTSItems(setting, onValueChange)
                    is TTSProviderSetting.Gemini -> geminiTTSItems(setting, onValueChange)
                    is TTSProviderSetting.MiniMax -> miniMaxTTSItems(setting, onValueChange)
                    is TTSProviderSetting.SystemTTS -> systemTTSItems(setting, onValueChange)
                    is TTSProviderSetting.Qwen -> qwenTTSItems(setting, onValueChange)
                    is TTSProviderSetting.Groq -> groqTTSItems(setting, onValueChange)
                    is TTSProviderSetting.XAI -> xAITTSItems(setting, onValueChange)
                    is TTSProviderSetting.MiMo -> miMoTTSItems(setting, onValueChange)
                    is TTSProviderSetting.ElevenLabs -> elevenLabsTTSItems(setting, onValueChange)
                    is TTSProviderSetting.FishAudio -> fishAudioTTSItems(setting, onValueChange)
                    is TTSProviderSetting.Step -> stepTTSItems(setting, onValueChange)
                    is TTSProviderSetting.Volcengine -> volcengineTTSItems(setting, onValueChange)
                    is TTSProviderSetting.DeepSeek -> deepSeekTTSItems(setting, onValueChange)
                }
            }
        }
    }
}

private fun ttsTypeLabel(providerClass: KClass<out TTSProviderSetting>): String =
    when (providerClass) {
        TTSProviderSetting.OpenAI::class -> "OpenAI"
        TTSProviderSetting.Gemini::class -> "Gemini"
        TTSProviderSetting.SystemTTS::class -> "System TTS"
        TTSProviderSetting.MiniMax::class -> "MiniMax"
        TTSProviderSetting.Qwen::class -> "Qwen"
        TTSProviderSetting.Groq::class -> "Groq"
        TTSProviderSetting.XAI::class -> "xAI"
        TTSProviderSetting.MiMo::class -> "MiMo"
        TTSProviderSetting.ElevenLabs::class -> "ElevenLabs"
        TTSProviderSetting.FishAudio::class -> "Fish Audio"
        TTSProviderSetting.Volcengine::class -> "火山引擎"
        TTSProviderSetting.Step::class -> "Step"
        TTSProviderSetting.DeepSeek::class -> "DeepSeek"
        else -> providerClass.simpleName ?: "Unknown"
    }

// 切换引擎沿用配置 ID，其余字段采用新类型的原始默认值。
internal fun TTSProviderSetting.changeEngine(type: KClass<out TTSProviderSetting>): TTSProviderSetting =
    when (type) {
        TTSProviderSetting.OpenAI::class -> TTSProviderSetting.OpenAI(id = id)
        TTSProviderSetting.MiMo::class -> TTSProviderSetting.MiMo(id = id)
        TTSProviderSetting.MiniMax::class -> TTSProviderSetting.MiniMax(id = id)
        TTSProviderSetting.Gemini::class -> TTSProviderSetting.Gemini(id = id)
        TTSProviderSetting.SystemTTS::class -> TTSProviderSetting.SystemTTS(id = id)
        TTSProviderSetting.Qwen::class -> TTSProviderSetting.Qwen(id = id)
        TTSProviderSetting.Groq::class -> TTSProviderSetting.Groq(id = id)
        TTSProviderSetting.XAI::class -> TTSProviderSetting.XAI(id = id)
        TTSProviderSetting.ElevenLabs::class -> TTSProviderSetting.ElevenLabs(id = id)
        TTSProviderSetting.FishAudio::class -> TTSProviderSetting.FishAudio(id = id)
        TTSProviderSetting.Step::class -> TTSProviderSetting.Step(id = id)
        TTSProviderSetting.Volcengine::class -> TTSProviderSetting.Volcengine(id = id)
        TTSProviderSetting.DeepSeek::class -> TTSProviderSetting.DeepSeek(id = id)
        else -> this
    }
