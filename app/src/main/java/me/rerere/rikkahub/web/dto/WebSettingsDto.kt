package me.rerere.rikkahub.web.dto

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.search.SearchServiceOptions
import kotlin.uuid.Uuid

/** Read-only SSE contract. Never serialize a settings subtree or use this as a write model. */
@Serializable
internal data class WebSettingsDto(
    val assistantId: Uuid,
    val chatModelId: Uuid,
    val favoriteModels: List<Uuid>,
    val assistants: List<Assistant>,
    val assistantTags: List<Tag>,
    val providers: List<Provider>,
    val mcpServers: List<McpServer>,
    val searchServices: List<SearchService>,
    val searchServiceSelected: Int,
    val modeInjections: List<Extension>,
    val lorebooks: List<Extension>,
    val quickMessages: List<QuickMessage>,
    val displaySetting: Display,
    val webServerJwtEnabled: Boolean,
) {
    @Serializable
    data class Assistant(
        val id: Uuid,
        val name: String,
        val avatar: AvatarInfo,
        val useAssistantAvatar: Boolean,
        val tags: List<Uuid>,
        val chatModelId: Uuid?,
        val reasoningLevel: ReasoningLevel,
        val enableWebSearch: Boolean,
        val mcpServers: Set<Uuid>,
        val modeInjectionIds: Set<Uuid>,
        val lorebookIds: Set<Uuid>,
        val quickMessageIds: Set<Uuid>,
    )

    @Serializable
    data class AvatarInfo(val content: String? = null, val url: String? = null)

    @Serializable
    data class Tag(val id: Uuid, val name: String)

    @Serializable
    data class Provider(val id: Uuid, val name: String, val enabled: Boolean, val models: List<Model>)

    @Serializable
    data class Model(
        val id: Uuid,
        val modelId: String,
        val displayName: String,
        val type: ModelType,
        val abilities: List<ModelAbility>,
        val tools: List<Tool>,
    )

    @Serializable
    data class Tool(val type: String)

    @Serializable
    data class McpServer(val id: Uuid, val commonOptions: McpOptions)

    @Serializable
    data class McpOptions(val name: String, val enable: Boolean, val tools: List<McpTool>)

    @Serializable
    data class McpTool(val enable: Boolean)

    @Serializable
    data class SearchService(val id: Uuid, val type: String)

    @Serializable
    data class Extension(val id: Uuid, val name: String, val enabled: Boolean, val description: String = "")

    @Serializable
    data class QuickMessage(val id: Uuid, val title: String, val content: String)

    @Serializable
    data class Display(
        val userNickname: String,
        val userAvatar: AvatarInfo,
        val showUserAvatar: Boolean,
        val showModelIcon: Boolean,
        val showModelName: Boolean,
        val showTokenUsage: Boolean,
        val showThinkingContent: Boolean,
        val autoCloseThinking: Boolean,
        val codeBlockAutoWrap: Boolean,
        val showLineNumbers: Boolean,
        val enableLatexRendering: Boolean,
        val sendOnEnter: Boolean,
        val pasteLongTextAsFile: Boolean,
        val pasteLongTextThreshold: Int,
    )
}

internal fun Settings.toWebSettings() = WebSettingsDto(
    assistantId = assistantId,
    chatModelId = chatModelId,
    favoriteModels = favoriteModels,
    assistants = assistants.map {
        WebSettingsDto.Assistant(
            id = it.id,
            name = it.name,
            avatar = it.avatar.toWebAvatar(),
            useAssistantAvatar = it.useAssistantAvatar,
            tags = it.tags,
            chatModelId = it.chatModelId,
            reasoningLevel = it.reasoningLevel,
            enableWebSearch = it.enableWebSearch,
            mcpServers = it.mcpServers,
            modeInjectionIds = it.modeInjectionIds,
            lorebookIds = it.lorebookIds,
            quickMessageIds = it.quickMessageIds,
        )
    },
    assistantTags = assistantTags.map { WebSettingsDto.Tag(it.id, it.name) },
    // History also resolves model names for providers that are no longer enabled.
    providers = providers.map { provider ->
        val models = provider.models.map { model ->
            WebSettingsDto.Model(
                id = model.id,
                modelId = model.modelId,
                displayName = model.displayName,
                type = model.type,
                abilities = model.abilities,
                tools = model.tools.map { tool ->
                    WebSettingsDto.Tool(
                        when (tool) {
                            BuiltInTools.Search -> "search"
                            BuiltInTools.UrlContext -> "url_context"
                            BuiltInTools.ImageGeneration -> "image_generation"
                        }
                    )
                },
            )
        }
        WebSettingsDto.Provider(provider.id, provider.name, provider.enabled, models)
    },
    mcpServers = mcpServers.map { server ->
        val options = server.commonOptions
        val tools = options.tools.map { WebSettingsDto.McpTool(it.enable) }
        WebSettingsDto.McpServer(server.id, WebSettingsDto.McpOptions(options.name, options.enable, tools))
    },
    searchServices = searchServices.map { WebSettingsDto.SearchService(it.id, it.webType()) },
    searchServiceSelected = searchServiceSelected,
    modeInjections = modeInjections.map { WebSettingsDto.Extension(it.id, it.name, it.enabled) },
    lorebooks = lorebooks.map { WebSettingsDto.Extension(it.id, it.name, it.enabled, it.description) },
    quickMessages = quickMessages.map { WebSettingsDto.QuickMessage(it.id, it.title, it.content) },
    displaySetting = with(displaySetting) {
        WebSettingsDto.Display(
            userNickname = userNickname,
            userAvatar = userAvatar.toWebAvatar(),
            showUserAvatar = showUserAvatar,
            showModelIcon = showModelIcon,
            showModelName = showModelName,
            showTokenUsage = showTokenUsage,
            showThinkingContent = showThinkingContent,
            autoCloseThinking = autoCloseThinking,
            codeBlockAutoWrap = codeBlockAutoWrap,
            showLineNumbers = showLineNumbers,
            enableLatexRendering = enableLatexRendering,
            sendOnEnter = sendOnEnter,
            pasteLongTextAsFile = pasteLongTextAsFile,
            pasteLongTextThreshold = pasteLongTextThreshold,
        )
    },
    webServerJwtEnabled = webServerJwtEnabled,
)

private fun Avatar.toWebAvatar() = when (this) {
    Avatar.Dummy -> WebSettingsDto.AvatarInfo()
    is Avatar.Emoji -> WebSettingsDto.AvatarInfo(content = content)
    is Avatar.Image -> WebSettingsDto.AvatarInfo(url = url.takeUnless { '?' in it || '#' in it || '@' in it })
}

// Keep the existing picker IDs without encoding credentials or user scripts even temporarily.
private fun SearchServiceOptions.webType(): String = when (this) {
    is SearchServiceOptions.BingLocalOptions -> "bing_local"
    is SearchServiceOptions.ZhipuOptions -> "zhipu"
    is SearchServiceOptions.DoubaoOptions -> "doubao"
    is SearchServiceOptions.TavilyOptions -> "tavily"
    is SearchServiceOptions.ExaOptions -> "exa"
    is SearchServiceOptions.SearXNGOptions -> "searxng"
    is SearchServiceOptions.LinkUpOptions -> "linkup"
    is SearchServiceOptions.BraveOptions -> "brave"
    is SearchServiceOptions.MetasoOptions -> "metaso"
    is SearchServiceOptions.OllamaOptions -> "ollama"
    is SearchServiceOptions.PerplexityOptions -> "perplexity"
    is SearchServiceOptions.FirecrawlOptions -> "firecrawl"
    is SearchServiceOptions.JinaOptions -> "jina"
    is SearchServiceOptions.BochaOptions -> "bocha"
    is SearchServiceOptions.RikkaHubOptions -> "rikkahub"
    is SearchServiceOptions.GrokOptions -> "grok"
    is SearchServiceOptions.TinyfishOptions -> "tinyfish"
    is SearchServiceOptions.SerperOptions -> "serper"
    is SearchServiceOptions.DeepSeekOptions -> "deepseek"
    is SearchServiceOptions.KimiOptions -> "kimi"
    is SearchServiceOptions.CustomJsOptions -> "custom_js"
}
