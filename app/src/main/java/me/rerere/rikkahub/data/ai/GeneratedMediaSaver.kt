package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.StepInput
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.ThinkTagParser
import me.rerere.rikkahub.data.files.FilesManager
import kotlin.time.Clock

/** Only a completed generation step owns the new inline images. No preview or tool output is saved here. */
internal class GeneratedMediaSaver(private val saveImage: suspend (String) -> String) {
    constructor(files: FilesManager) : this(files::saveGeneratedImage)

    suspend fun save(message: UIMessage, newPartsFrom: Int): UIMessage {
        var saved: MutableList<UIMessagePart>? = null
        for (i in newPartsFrom until message.parts.size) {
            val image = message.parts[i] as? UIMessagePart.Image ?: continue
            if (!image.url.startsWith("data:image")) continue
            val parts = saved ?: message.parts.toMutableList().also { saved = it }
            parts[i] = image.copy(url = saveImage(image.url))
        }
        return saved?.let { message.copy(parts = it) } ?: message
    }
}

internal class ChatStepHooks(
    private val saver: GeneratedMediaSaver,
    private val takePendingParts: suspend () -> List<UIMessagePart>,
    private val prepareOriginal: (suspend (StepInput, StepRequest?) -> StepRequest)? = null,
    private val prepare: suspend (List<UIMessage>, StepRequest?) -> StepRequest,
) : AgentHooks {
    override suspend fun prepareStep(messages: List<UIMessage>) = prepare(messages, null)
    override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest) = prepare(messages, rejected)
    override suspend fun prepareStep(input: StepInput, rejected: StepRequest?): StepRequest? =
        prepareOriginal?.invoke(input, rejected) ?: super.prepareStep(input, rejected)
    override suspend fun pendingParts() = takePendingParts()

    override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
        ThinkTagParser.parse(message, newPartsFrom, Clock.System.now(), finished = false)

    override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
        saver.save(ThinkTagParser.parse(message, newPartsFrom, Clock.System.now(), finished = true), newPartsFrom)
}
