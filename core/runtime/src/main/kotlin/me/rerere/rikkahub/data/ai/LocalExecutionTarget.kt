package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.GoogleCompatibility
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.activeClientCompat
import me.rerere.ai.provider.requestPath
import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.ai.provider.usesResponsesApi
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.utils.JsonInstant

// The route already binds the profile and protocol. Ignore inactive profile overrides and
// encodings the current protocol cannot send. Keep the existing non-Google fingerprint slot.
internal val GoogleCompatibility?.toolRequestKey: String
    get() = if (this == null) "STANDARD" else "${options.policy.name}:$toolConfigEncoding"

/** Resolved for one local execution. Not a serializable conversation setting or a permission grant. */
class LocalExecutionTarget(
    model: Model,
    setting: ProviderSetting,
    val stream: Boolean,
) {
    // ProviderSetting is mutable and Model may point back to a complete provider graph. Keep only
    // detached request values; Provider still receives its existing setting type at dispatch.
    private val catalog = model.reasoningCatalog?.let { it.copy(efforts = it.efforts.toList()) }
    val model = model.executionSnapshot()
    val setting = setting.executionSnapshot()
    val capabilities: ProviderCapabilities = ProviderCapabilities.resolve(this.setting, this.model.copy(reasoningCatalog = catalog))

    val source by lazy { this.setting.executionSource(this.model, this.model.customHeaders) }

    // Route identity is intentionally narrower (persisted approvals). A retry must also stop
    // on capability loss, changed custom payload or a change in what history may be replayed.
    val requestKey by lazy {
        val p = this.setting
        val m = this.model
        fingerprint(JsonInstant.encodeToString(listOf(
            routeKey(), source.continuationKey,
            JsonInstant.encodeToString(m.copy(displayName = "", searchDefault = SearchDefault.PRESET)),
            capabilities.book.toString(), capabilities.pdf.name, capabilities.google.toolRequestKey, capabilities.thoughtPolicy.name,
            (p as? ProviderSetting.OpenAI)?.includeHistoryReasoning?.toString(),
            (p as? ProviderSetting.Google)?.let { "${it.useNativeFileUpload}:${it.useInlineFileUpload}" },
        )))
    }

    fun copy(
        model: Model = this.model.copy(reasoningCatalog = catalog),
        setting: ProviderSetting = this.setting,
        stream: Boolean = this.stream,
    ) = LocalExecutionTarget(model, setting, stream)

    override fun toString() = "LocalExecutionTarget(model=${model.id}, provider=${setting.id}, stream=$stream)"
}

private fun Model.executionSnapshot() = copy(
    customHeaders = customHeaders.toList(),
    customBodies = customBodies.toList(),
    inputModalities = inputModalities.toList(),
    outputModalities = outputModalities.toList(),
    abilities = abilities.toList(),
    reasoningCatalog = null,
    tools = tools - BuiltInTools.Search,
    providerOverwrite = null,
)

private fun ProviderSetting.executionSnapshot(): ProviderSetting {
    val detached = copyProvider(models = emptyList(), customHeaders = customHeaders.toList())
    return if (detached is ProviderSetting.ApiKey) {
        detached.withQuotaQuery(detached.quotaQuery.copy(headers = detached.quotaQuery.headers.toList()))
    } else {
        detached
    }
}

fun Model.targetOn(owner: ProviderSetting, stream: Boolean = false): LocalExecutionTarget? {
    if (!availableOn(owner)) return null
    return LocalExecutionTarget(this, providerOverwrite ?: owner, stream)
}

fun Model.availableOn(owner: ProviderSetting): Boolean {
    if (type != me.rerere.ai.provider.ModelType.CHAT || modelId.isBlank() || !owner.enabled) return false
    val setting = providerOverwrite ?: owner
    return setting.enabled && (setting !is ProviderSetting.Account || setting.credential != null)
}

/** Only the selected route/identity, never sibling models, display names or sampling defaults.
 * Compare in memory; persist only an opaque digest for pending approvals. */
fun LocalExecutionTarget.routeKey(): String {
    val endpoint = setting as? ProviderSetting.ApiKey
    val fields = listOf(
        setting.id.toString(), model.id.toString(), model.modelId, endpoint?.baseUrl, endpoint?.apiKey,
        JsonInstant.encodeToString(setting.customHeaders), JsonInstant.encodeToString(model.customHeaders),
    ) + when (val p = setting) {
        // call-v2 stored boolean strings, not enum names. Vertex fallback predates gateway
        // mode: keep its raw flag (service account and location are already bound below).
        is ProviderSetting.Google -> listOf("google", p.vertexAI.toString(), p.projectId, p.location,
            p.useServiceAccount.toString(), p.serviceAccountEmail, p.privateKey,
            (if (p.vertexAI) p.useInteractionsApi else p.usesInteractionsApi()).toString())
        is ProviderSetting.OpenAI -> listOf("openai", p.usesResponsesApi().toString(), p.requestPath)
        is ProviderSetting.Claude -> listOf("claude")
        is ProviderSetting.Account -> listOf(if (p is ProviderSetting.ChatGPT) "chatgpt" else "grok",
            p.credential?.let { it.accountId ?: it.email ?: it.accessToken })
    } + if (setting.activeClientCompat != ClientCompatProfile.NONE) {
        listOf("compat:${setting.activeClientCompat.name}")
    } else emptyList()
    return fingerprint(JsonInstant.encodeToString(fields))
}
