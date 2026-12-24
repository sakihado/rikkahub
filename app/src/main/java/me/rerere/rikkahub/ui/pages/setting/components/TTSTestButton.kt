package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalTTSState

// 用当前选中的 TTS 念一句测试文本，播放中再点一次停止
@Composable
internal fun TTSTestButton() {
    val tts = LocalTTSState.current
    val isSpeaking by tts.isSpeaking.collectAsState()
    val isAvailable by tts.isAvailable.collectAsState()
    if (!isAvailable) return

    val testText = stringResource(R.string.setting_tts_page_test_text)
    val height = ButtonDefaults.ExtraSmallContainerHeight
    Button(
        onClick = {
            if (!isSpeaking) {
                tts.speak(testText)
            } else {
                tts.stop()
            }
        },
        // 按下时圆角收紧
        shapes = ButtonDefaults.shapesFor(height),
        modifier = Modifier.heightIn(min = height),
        colors = if (isSpeaking) {
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            )
        } else ButtonDefaults.buttonColors(),
        contentPadding = ButtonDefaults.contentPaddingFor(height, hasStartIcon = true),
    ) {
        Icon(
            imageVector = if (isSpeaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)),
        )
        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
        Text(
            text = if (isSpeaking) stringResource(R.string.stop) else stringResource(R.string.test_tts),
            style = ButtonDefaults.textStyleFor(height),
        )
    }
}
