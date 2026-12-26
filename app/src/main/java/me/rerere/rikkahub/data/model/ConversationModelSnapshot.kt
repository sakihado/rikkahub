package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage

/**
 * 用快照还原出一个只用于展示名称和图标的 [Model]
 *
 * 仅在按 [modelId] 查不到模型时使用；其余字段都是默认值，不能拿它发起请求。
 */
internal fun UIMessage.snapshotModel(): Model? {
    val id = modelId ?: return null
    val snapshot = modelSnapshot ?: return null
    return Model(modelId = snapshot.modelId, displayName = snapshot.displayName, id = id)
}
