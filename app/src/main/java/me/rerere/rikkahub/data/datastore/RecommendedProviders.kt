package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting

/** 推荐面板的添加模板。已删除项只提供初始值，绝不恢复本地配置。 */
val RECOMMENDED_PROVIDERS: List<ProviderSetting> = listOf(
    ProviderSetting.OpenAI(
        id = STA1N_PROVIDER_ID,
        name = "STA1N API🍪",
        baseUrl = "https://sta1n.ai/v1",
        apiKey = "",
        enabled = true,
    ),
    ProviderSetting.OpenAI(
        id = NA_API_PROVIDER_ID,
        name = "钠API",
        baseUrl = "https://naapi.cc/v1",
        apiKey = "",
        enabled = true,
    ),
    ProviderSetting.OpenAI(
        id = APIMART_PROVIDER_ID,
        name = "APIMart",
        baseUrl = "https://api.apimart.ai/v1",
        apiKey = "",
        enabled = true,
    ),
    ProviderSetting.OpenAI(
        id = MARU_CODE_PROVIDER_ID,
        name = "MaruCode",
        baseUrl = "https://api.muteki.site/v1",
        apiKey = "",
        enabled = true,
        useResponseApi = true,
    ),
    ProviderSetting.OpenAI(
        id = SEAN_AI_PROVIDER_ID,
        name = "Sean AI",
        baseUrl = "https://api.seanaiai.org/v1",
        apiKey = SEAN_AI_TRIAL_API_KEY,
        enabled = true,
        models = SEAN_AI_MODELS,
    ),
    ProviderSetting.OpenAI(
        id = WEN_PROVIDER_ID,
        name = "小力孩文游AI",
        baseUrl = "https://wen.ygxnhzy.cn/v1",
        apiKey = "",
        enabled = true,
    ),
)
