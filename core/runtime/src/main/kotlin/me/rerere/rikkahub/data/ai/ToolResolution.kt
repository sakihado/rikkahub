package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.rikkahub.data.model.SearchMode

const val MODEL_SEARCH = "model_search"

/** Resolve demand before discovery. A normal chat always needs history and working notes;
 * a tool-less request does not. A search proxy is never itself a reason to split. */
class ToolResolution internal constructor(
    val functions: Boolean,
    val search: SearchMode,
    val separate: Boolean,
    val builtIns: Set<BuiltInTools>,
    val searchUnavailable: String?,
    val suppressed: Set<BuiltInTools>,
) {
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
    val separate = requested == SearchMode.BUILT_IN && functions && caps?.supportsBuiltInSearch == true &&
        caps.google?.options?.policy == GoogleToolPolicy.SEPARATE_REQUEST
    val reason = when (requested) {
        SearchMode.OFF -> null
        SearchMode.EXTERNAL -> when {
            !functions -> "外部搜索需要模型支持函数工具"
            !externalAvailable -> "所选搜索服务不可用"
            else -> null
        }
        SearchMode.BUILT_IN -> when {
            caps?.supportsBuiltInSearch != true -> "当前模型或协议不支持内置搜索"
            !separate && !caps.allowsBuiltInTools(functions) -> "本轮保留函数工具，未提供模型搜索；可改为仅搜索"
            else -> null
        }
    }
    val search = if (reason == null) requested else SearchMode.OFF
    val others = this?.model?.tools.orEmpty() - BuiltInTools.Search
    val native = if (searchOnly) emptySet() else caps?.allowedBuiltIns(others, functions).orEmpty()
    val builtIns = if (search == SearchMode.BUILT_IN && !separate) native + BuiltInTools.Search else native
    return ToolResolution(functions, search, separate, builtIns, reason, others - native)
}
