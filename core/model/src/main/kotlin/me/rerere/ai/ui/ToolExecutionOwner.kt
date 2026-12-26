package me.rerere.ai.ui

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive

/** Authority comes from the producing backend, never from the tool name or its approval state. */
@Serializable(with = ToolExecutionOwnerSerializer::class)
enum class ToolExecutionOwner {
    RIKKAHUB_LOCAL,
    ACP_REMOTE_AGENT,
    ACP_CLIENT_BRIDGE,
    SUBAGENT,
    UNKNOWN,
}

internal object ToolExecutionOwnerSerializer : KSerializer<ToolExecutionOwner> {
    override val descriptor = PrimitiveSerialDescriptor("ToolExecutionOwner", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ToolExecutionOwner) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): ToolExecutionOwner {
        val name = if (decoder is JsonDecoder) {
            (decoder.decodeJsonElement() as? JsonPrimitive)?.takeIf { it.isString }?.content
        } else {
            decoder.decodeString()
        }
        // An unrecognized or malformed *present* owner is not a legacy call.
        return ToolExecutionOwner.entries.firstOrNull { it.name == name } ?: ToolExecutionOwner.UNKNOWN
    }
}
