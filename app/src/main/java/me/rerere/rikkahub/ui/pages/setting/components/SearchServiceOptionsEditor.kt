package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.CodeTextField
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.search.DoubaoSearchMode
import me.rerere.search.KimiSearchService
import me.rerere.search.SearchServiceOptions

// 各搜索源的参数编辑项，统一落在同一个 CardGroup 里。
// 这里只负责界面分发，字段名、trim 与数字解析与原先逐项保持一致。
@Suppress("UNCHECKED_CAST")
internal fun CardGroupScope.searchServiceOptionsItems(
    options: SearchServiceOptions,
    onUpdateOptions: (SearchServiceOptions) -> Unit,
) {
    when (options) {
        is SearchServiceOptions.TavilyOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            segmentedItem(
                label = { Text(stringResource(R.string.search_detail_depth)) },
                values = listOf("basic", "advanced"),
                selected = options.depth,
                text = { it.replaceFirstChar { c -> c.uppercase() } },
            ) { onUpdateOptions(options.copy(depth = it)) }
            switchItem(
                checked = options.includeAnswer,
                onCheckedChange = { onUpdateOptions(options.copy(includeAnswer = it)) },
                supportingContent = {
                    Text("Let Tavily generate an answer summary alongside the search results")
                },
                headlineContent = { Text("Include Answer") },
            )
        }

        is SearchServiceOptions.ExaOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.ZhipuOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.DoubaoOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            segmentedItem(
                label = { Text("Mode") },
                values = DoubaoSearchMode.entries,
                selected = options.mode,
                text = { it.name.lowercase().replaceFirstChar(Char::uppercase) },
            ) { onUpdateOptions(options.copy(mode = it)) }
        }

        is SearchServiceOptions.SearXNGOptions -> {
            textItem(R.string.search_detail_api_url, options.url) { onUpdateOptions(options.copy(url = it)) }
            textItem(R.string.search_detail_engines, options.engines) { onUpdateOptions(options.copy(engines = it)) }
            textItem(R.string.search_detail_language, options.language) { onUpdateOptions(options.copy(language = it)) }
            textItem(R.string.search_detail_username, options.username) { onUpdateOptions(options.copy(username = it)) }
            textItem(R.string.search_detail_password, options.password) { onUpdateOptions(options.copy(password = it)) }
        }

        is SearchServiceOptions.LinkUpOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            segmentedItem(
                label = { Text(stringResource(R.string.search_detail_depth)) },
                values = listOf("standard", "deep"),
                selected = options.depth,
                text = { it.replaceFirstChar { c -> c.uppercase() } },
            ) { onUpdateOptions(options.copy(depth = it)) }
        }

        is SearchServiceOptions.BraveOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.MetasoOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.OllamaOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.PerplexityOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            textItem(
                label = R.string.search_detail_max_tokens,
                value = options.maxTokens?.takeIf { it > 0 }?.toString() ?: "",
                keyboardType = KeyboardType.Number,
            ) { onUpdateOptions(options.copy(maxTokens = it.toIntOrNull())) }
            textItem(
                label = R.string.search_detail_max_tokens_per_page,
                value = options.maxTokensPerPage?.takeIf { it > 0 }?.toString() ?: "",
                keyboardType = KeyboardType.Number,
            ) { onUpdateOptions(options.copy(maxTokensPerPage = it.toIntOrNull())) }
        }

        // 本地 Bing 没有可编辑的参数，只显示下方的说明
        is SearchServiceOptions.BingLocalOptions -> Unit

        is SearchServiceOptions.FirecrawlOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.JinaOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            textItem(
                label = R.string.search_detail_search_url,
                value = options.searchUrl,
                placeholder = "https://s.jina.ai/",
            ) { onUpdateOptions(options.copy(searchUrl = it.trim())) }
            textItem(
                label = R.string.search_detail_scrape_url,
                value = options.scrapeUrl,
                placeholder = "https://r.jina.ai/",
            ) { onUpdateOptions(options.copy(scrapeUrl = it.trim())) }
        }

        is SearchServiceOptions.BochaOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            switchItem(
                checked = options.summary,
                onCheckedChange = { onUpdateOptions(options.copy(summary = it)) },
                supportingContent = { Text(stringResource(R.string.search_detail_summary_desc)) },
                headlineContent = { Text(stringResource(R.string.search_detail_summary)) },
            )
        }

        is SearchServiceOptions.RikkaHubOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            segmentedItem(
                label = { Text(stringResource(R.string.search_detail_depth)) },
                values = listOf("standard", "deep"),
                selected = options.depth,
                text = { it.replaceFirstChar { c -> c.uppercase() } },
            ) { onUpdateOptions(options.copy(depth = it)) }
        }

        is SearchServiceOptions.GrokOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            textItem(R.string.search_detail_model, options.model) { onUpdateOptions(options.copy(model = it)) }
            textItem(R.string.search_detail_custom_url, options.customUrl) {
                onUpdateOptions(options.copy(customUrl = it))
            }
            textItem(
                label = R.string.search_detail_system_prompt,
                value = options.systemPrompt,
                minLines = 3,
            ) { onUpdateOptions(options.copy(systemPrompt = it)) }
        }

        is SearchServiceOptions.TinyfishOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.SerperOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.DeepSeekOptions -> apiKeyItem(options.apiKey) {
            onUpdateOptions(options.copy(apiKey = it))
        }

        is SearchServiceOptions.KimiOptions -> {
            apiKeyItem(options.apiKey) { onUpdateOptions(options.copy(apiKey = it)) }
            formItem(headlineContent = { Text(stringResource(R.string.search_detail_api_url)) }) {
                OutlinedTextField(
                    value = options.baseUrl,
                    onValueChange = { onUpdateOptions(options.copy(baseUrl = it.trim())) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(KimiSearchService.DEFAULT_BASE_URL) },
                    supportingText = {
                        Text("${KimiSearchService.DEFAULT_BASE_URL} / ${KimiSearchService.GLOBAL_BASE_URL}")
                    },
                )
            }
        }

        is SearchServiceOptions.CustomJsOptions -> {
            formItem(headlineContent = { Text(stringResource(R.string.search_detail_name)) }) {
                OutlinedTextField(
                    value = options.name,
                    onValueChange = { onUpdateOptions(options.copy(name = it)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.search_detail_custom_search_placeholder)) },
                )
            }
            formItem(headlineContent = { Text(stringResource(R.string.search_detail_search_script)) }) {
                CodeTextField(
                    value = options.searchScript,
                    onValueChange = { onUpdateOptions(options.copy(searchScript = it)) },
                    language = "javascript",
                    modifier = Modifier.fillMaxWidth(),
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 8, maxHeightInLines = 20),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
            }
            formItem(
                headlineContent = { Text(stringResource(R.string.search_detail_scrape_script)) },
                supportingContent = { Text(stringResource(R.string.search_detail_scrape_script_desc)) },
            ) {
                CodeTextField(
                    value = options.scrapeScript,
                    onValueChange = { onUpdateOptions(options.copy(scrapeScript = it)) },
                    language = "javascript",
                    modifier = Modifier.fillMaxWidth(),
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 4, maxHeightInLines = 20),
                    placeholder = {
                        Text(
                            text = SearchServiceOptions.CustomJsOptions.DEFAULT_SCRAPE_SCRIPT.trimIndent(),
                            style = MaterialTheme.typography.bodySmall.merge(fontFamily = JetbrainsMono),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun CardGroupScope.apiKeyItem(value: String, onValueChange: (String) -> Unit) {
    textItem(R.string.search_detail_api_key, value, onValueChange = onValueChange)
}

private fun CardGroupScope.textItem(
    label: Int,
    value: String,
    placeholder: String? = null,
    keyboardType: KeyboardType? = null,
    minLines: Int = 1,
    onValueChange: (String) -> Unit,
) {
    formItem(headlineContent = { Text(stringResource(label)) }) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = placeholder?.let { { Text(it) } },
            keyboardOptions = if (keyboardType != null) {
                KeyboardOptions(keyboardType = keyboardType)
            } else {
                KeyboardOptions.Default
            },
            minLines = minLines,
        )
    }
}

private fun <T> CardGroupScope.segmentedItem(
    label: @androidx.compose.runtime.Composable () -> Unit,
    values: List<T>,
    selected: T,
    text: (T) -> String,
    onSelect: (T) -> Unit,
) {
    formItem(headlineContent = label) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            values.forEachIndexed { index, value ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = values.size),
                    onClick = { onSelect(value) },
                    selected = selected == value,
                ) {
                    Text(text(value))
                }
            }
        }
    }
}
