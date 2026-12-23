package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.Uuid

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    @Serializable
    @SerialName("chart_display")
    data object ChartDisplay : LocalToolOption()

    @Serializable
    @SerialName("phone_use")
    data object PhoneUse : LocalToolOption()

    @Serializable
    @SerialName("android_shell")
    data object AndroidShell : LocalToolOption()

    /** Only an explicit assistant setting grants delegation. Null inherits the active conversation model. */
    @Serializable
    @SerialName("delegate_task")
    data class Subagents(val modelId: Uuid? = null) : LocalToolOption()

    @Serializable
    @SerialName("session_diagnostics")
    data object SessionDiagnostics : LocalToolOption()

    @Serializable
    @SerialName("global_diagnostics")
    data object GlobalDiagnostics : LocalToolOption()
}

/** Only a recognized entry grants a tool. Keep the original list format on write. */
internal object LenientLocalToolOptionListSerializer :
    KSerializer<List<LocalToolOption>> by ListSerializer(LocalToolOption.serializer()) {
    override fun deserialize(decoder: Decoder): List<LocalToolOption> {
        if (decoder !is JsonDecoder) return ListSerializer(LocalToolOption.serializer()).deserialize(decoder)
        val entries = decoder.decodeJsonElement() as? JsonArray
            ?: throw SerializationException("Expected localTools array")
        return entries.mapNotNull { entry ->
            val type = (entry as? JsonObject)?.get("type") as? JsonPrimitive
            if (type?.isString != true) return@mapNotNull null
            try {
                decoder.json.decodeFromJsonElement(LocalToolOption.serializer(), entry)
            } catch (_: SerializationException) {
                // Unknown polymorphic type. Never substitute the missing-field default.
                null
            }
        }
    }
}
