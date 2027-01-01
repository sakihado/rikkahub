package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.rikkahub.data.model.SearchMode

const val MODEL_SEARCH = "model_search"

/** Offered method, never a claim that search ran. Restrictions distinguish saved intent from exposure. */
enum class SearchDelivery(val effective: SearchMode, val restriction: String? = null) {
    OFF(SearchMode.OFF),
    EXTERNAL(SearchMode.EXTERNAL),
    NATIVE(SearchMode.BUILT_IN),
    MIXED(SearchMode.BUILT_IN),
    SEPARATE(SearchMode.BUILT_IN),
    SEARCH_ONLY(SearchMode.BUILT_IN),
    KEEP_FUNCTIONS(SearchMode.OFF, "本轮保留函数工具，未提供模型搜索；可改为仅搜索"),
    UNSUPPORTED(SearchMode.OFF, "当前模型或协议不支持内置搜索"),
    NEEDS_FUNCTIONS(SearchMode.OFF, "外部搜索需要模型支持函数工具"),
    SERVICE_UNAVAILABLE(SearchMode.OFF, "所选搜索服务不可用"),
}

/** Resolve demand before discovery. A normal chat always needs history and working notes;
 * a tool-less request does not. A search proxy is never itself a reason to split. */
class ToolResolution internal constructor(
    val functions: Boolean,
    val delivery: SearchDelivery,
    val builtIns: Set<BuiltInTools>,
    val suppressed: Set<BuiltInTools>,
) {
    val search get() = delivery.effective
    val separate get() = delivery == SearchDelivery.SEPARATE
    val searchUnavailable get() = delivery.restriction

    /** After filtering, delegation and collaboration, fail closed rather than switch strategies. */
    fun checkExecutors(tools: List<Tool>) {
        check(tools.any { it.name != MODEL_SEARCH } == functions &&
            tools.count { it.name == MODEL_SEARCH } == (if (separate) 1 else 0)) { "本轮工具组合已变化，请重新发送" }
    }
}

fun LocalExecutionTarget?.resolveTools(
    requested: SearchMode,
    externalAvailable: Boolean,
    needsFunctions: Boolean,
    searchOnly: Boolean = false,
): ToolResolution {
    val caps = this?.capabilities
    if (searchOnly) check(requested == SearchMode.BUILT_IN && caps?.google != null && caps.supportsBuiltInSearch) {
        "本条仅搜索需要可用的 Google 连接并选中模型搜索，已阻止发送"
    }
    val functions = !searchOnly && needsFunctions && caps?.supportsFunctions == true
    val google = caps?.google
    val delivery = when (requested) {
        SearchMode.OFF -> SearchDelivery.OFF
        SearchMode.EXTERNAL -> when {
            !functions -> SearchDelivery.NEEDS_FUNCTIONS
            !externalAvailable -> SearchDelivery.SERVICE_UNAVAILABLE
            else -> SearchDelivery.EXTERNAL
        }
        SearchMode.BUILT_IN -> when {
            caps?.supportsBuiltInSearch != true -> SearchDelivery.UNSUPPORTED
            searchOnly -> SearchDelivery.SEARCH_ONLY
            !functions || google == null -> SearchDelivery.NATIVE
            google.options.policy == GoogleToolPolicy.SEPARATE_REQUEST -> SearchDelivery.SEPARATE
            !caps.allowsBuiltInTools(functions) -> SearchDelivery.KEEP_FUNCTIONS
            else -> SearchDelivery.MIXED
        }
    }
    val others = this?.model?.tools.orEmpty() - BuiltInTools.Search
    val native = if (searchOnly) emptySet() else caps?.allowedBuiltIns(others, functions).orEmpty()
    val builtIns = if (delivery.effective == SearchMode.BUILT_IN && delivery != SearchDelivery.SEPARATE) {
        native + BuiltInTools.Search
    } else native
    return ToolResolution(functions, delivery, builtIns, others - native)
}
