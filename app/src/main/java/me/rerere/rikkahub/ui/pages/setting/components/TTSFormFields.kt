package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.ui.components.SelectTextField

internal fun CardGroupScope.ttsApiKeyItem(
    value: String,
    placeholder: (@Composable () -> Unit)? = null,
    description: @Composable () -> Unit = { Text(stringResource(R.string.setting_tts_page_api_key_description)) },
    onChange: (String) -> Unit,
) = formItem(
    headlineContent = { Text(stringResource(R.string.setting_tts_page_api_key)) },
    supportingContent = description,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) HugeIcons.ViewOff else HugeIcons.View,
                    contentDescription = if (visible) "隐藏 API Key" else "显示 API Key",
                )
            }
        },
        placeholder = placeholder,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal fun CardGroupScope.ttsBaseUrlItem(
    value: String,
    placeholder: @Composable () -> Unit = { Text(stringResource(R.string.setting_tts_page_base_url_placeholder)) },
    description: (@Composable () -> Unit)? = { Text(stringResource(R.string.setting_tts_page_base_url_description)) },
    onChange: (String) -> Unit,
) = formItem(
    headlineContent = { Text(stringResource(R.string.setting_tts_page_base_url)) },
    supportingContent = description,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = placeholder,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal fun CardGroupScope.ttsModelItem(
    value: String,
    placeholder: @Composable () -> Unit,
    onChange: (String) -> Unit,
) = formItem(
    headlineContent = { Text(stringResource(R.string.setting_tts_page_model)) },
    supportingContent = { Text(stringResource(R.string.setting_tts_page_model_description)) },
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = placeholder,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

// 允许输入未列出的音色。展示名称与实际写入的 ID 分离。
@Composable
internal fun TTSVoiceField(
    value: String,
    voices: List<Pair<String, String>>,
    placeholder: (@Composable () -> Unit)? = null,
    onChange: (String) -> Unit,
) {
    SelectTextField(
        value = value,
        options = voices,
        onValueChange = onChange,
        onOptionSelected = { onChange(it.first) },
        optionToString = { it.second },
        placeholder = placeholder,
        modifier = Modifier.fillMaxWidth(),
    )
}
