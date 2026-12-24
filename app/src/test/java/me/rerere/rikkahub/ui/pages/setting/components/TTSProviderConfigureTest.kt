package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class TTSProviderConfigureTest {
    @Test
    fun `every engine keeps the configuration id and round trips through settings JSON`() {
        val original = TTSProviderSetting.OpenAI(name = "custom", voice = "custom-voice")
        for (type in TTSProviderSetting.Types) {
            val setting = original.changeEngine(type)
            assertEquals(type, setting::class)
            assertEquals(original.id, setting.id)
            val json = JsonInstant.encodeToString<TTSProviderSetting>(setting)
            assertEquals(setting, JsonInstant.decodeFromString<TTSProviderSetting>(json))
        }
    }
}
