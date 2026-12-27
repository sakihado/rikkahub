package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Setting07
import me.rerere.rikkahub.R

@Composable
fun ConversationSystemPromptButton(
    customSystemPrompt: String?,
    active: Boolean,
    onSystemPromptChange: (String?) -> Unit,
    supplementalPrompt: String? = null,
    onSupplementalPromptChange: ((String?) -> Unit)? = null,
) {
    val inactive = !active && !customSystemPrompt.isNullOrBlank()
    val hasSupplemental = !supplementalPrompt.isNullOrBlank()
    var expanded by rememberSaveable { mutableStateOf(false) }
    // 提示词可能很大，不放进 saved state 以免触发 TransactionTooLargeException
    var editText by remember(customSystemPrompt) {
        mutableStateOf(customSystemPrompt ?: "")
    }
    var supplementalText by remember(supplementalPrompt) {
        mutableStateOf(supplementalPrompt ?: "")
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TextButton(
            onClick = { expanded = !expanded },
        ) {
            Icon(
                imageVector = HugeIcons.Setting07,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.size(4.dp))
            val baseLabel = stringResource(when {
                inactive -> R.string.chat_prompt_inactive
                active -> R.string.chat_prompt_active
                else -> R.string.chat_page_conversation_system_prompt
            })
            Text(
                text = if (hasSupplemental) {
                    stringResource(R.string.chat_prompt_with_instructions, baseLabel)
                } else baseLabel,
                style = MaterialTheme.typography.labelSmall,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (inactive) {
                    Text(
                        text = stringResource(R.string.chat_prompt_inactive_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.chat_page_conversation_system_prompt_hint)) },
                    minLines = 3,
                    maxLines = 8,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.align(Alignment.End),
                ) {
                    if (!customSystemPrompt.isNullOrBlank()) {
                        TextButton(
                            onClick = {
                                editText = ""
                                onSystemPromptChange(null)
                            },
                        ) {
                            Text(stringResource(if (inactive) R.string.clear else R.string.chat_page_conversation_system_prompt_clear))
                        }
                    }
                    TextButton(
                        enabled = editText.isNotBlank() && (inactive || editText != customSystemPrompt),
                        onClick = {
                            onSystemPromptChange(editText)
                            expanded = false
                        },
                    ) {
                        Text(stringResource(if (inactive) R.string.chat_prompt_enable else R.string.chat_page_conversation_system_prompt_save))
                    }
                }
                if (hasSupplemental && onSupplementalPromptChange != null) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.chat_supplemental_instructions_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = supplementalText,
                        onValueChange = { supplementalText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.chat_supplemental_instructions_label)) },
                        minLines = 2,
                        maxLines = 6,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        TextButton(
                            onClick = {
                                supplementalText = ""
                                onSupplementalPromptChange(null)
                            },
                        ) {
                            Text(stringResource(R.string.clear))
                        }
                        TextButton(
                            enabled = supplementalText.isNotBlank() && supplementalText != supplementalPrompt,
                            onClick = {
                                onSupplementalPromptChange(supplementalText)
                                expanded = false
                            },
                        ) {
                            Text(stringResource(R.string.chat_page_conversation_system_prompt_save))
                        }
                    }
                }
            }
        }
    }
}
