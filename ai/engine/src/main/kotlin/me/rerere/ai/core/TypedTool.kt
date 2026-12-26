package me.rerere.ai.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json

data class ToolField(val description: String, val range: IntRange? = null)

/** Flat, deterministic @Serializable arguments only. Use Tool directly for dynamic or nested schemas. */
fun <T : Any> typedTool(
    name: String,
    description: String,
    serializer: KSerializer<T>,
    fields: Map<String, ToolField>,
    systemPrompt: (Model, List<UIMessage>) -> String = { _, _ -> "" },
    isReadOnly: Boolean = false,
    approvalPolicy: (T) -> ApprovalGate.Requirement = { ApprovalGate.Requirement.Allow },
    execute: suspend (T) -> List<UIMessagePart>,
): Tool {
    val descriptor = serializer.descriptor
    require(descriptor.kind == StructureKind.CLASS) { "$name requires an argument class" }
    val arguments = List(descriptor.elementsCount) { index ->
        val key = descriptor.getElementName(index)
        val field = requireNotNull(fields[key]) { "Missing description for $name.$key" }
        val type = descriptor.getElementDescriptor(index)
        val wireType = when (type.kind) {
            PrimitiveKind.STRING -> "string"
            PrimitiveKind.INT -> "integer"
            PrimitiveKind.BOOLEAN -> "boolean"
            else -> error("Unsupported parameter $name.$key; use a hand-written Tool")
        }
        require(field.range == null || (wireType == "integer" && !field.range.isEmpty())) { "Invalid range for $name.$key" }
        Argument(key, wireType, field, !descriptor.isElementOptional(index), type.isNullable)
    }
    require(arguments.size == fields.size) { "Unknown parameter description for $name" }
    val schema = InputSchema.Obj(
        properties = buildJsonObject { arguments.forEach { put(it.key, it.schema()) } },
        required = arguments.filter { it.required }.map { it.key }.ifEmpty { null },
    )

    // The gate may run again after approval. Never cache a previous call's decoded arguments.
    fun decode(input: JsonElement): T {
        if (input !is JsonObject) throw InvalidArguments("$name expects a JSON object")
        arguments.forEach { it.check(input[it.key]) }
        return try {
            json.decodeFromJsonElement(serializer, input)
        } catch (_: SerializationException) {
            // Decoder messages can contain the entire input.
            throw InvalidArguments("Invalid arguments for $name; check the parameter schema")
        }
    }

    return Tool(
        name = name,
        description = description,
        parameters = { schema },
        systemPrompt = systemPrompt,
        isReadOnly = isReadOnly,
        approvalPolicy = { input ->
            try {
                approvalPolicy(decode(input))
            } catch (e: InvalidArguments) {
                ApprovalGate.Requirement.Reject(e.reason)
            }
        },
        execute = { input -> execute(decode(input)) },
    )
}

private class InvalidArguments(val reason: String) : IllegalArgumentException(reason)

private data class Argument(
    val key: String,
    val type: String,
    val field: ToolField,
    val required: Boolean,
    val nullable: Boolean,
) {
    fun schema() = buildJsonObject {
        put("type", type)
        put("description", field.description)
        field.range?.let {
            put("minimum", it.first)
            put("maximum", it.last)
        }
    }

    fun check(value: JsonElement?) {
        if (value == null) {
            if (required) throw InvalidArguments("$key is required")
            return
        }
        if (value is JsonNull && nullable) return
        val primitive = value as? JsonPrimitive
        val valid = when (type) {
            "string" -> primitive?.isString == true
            "integer" -> primitive?.intOrNull != null
            "boolean" -> primitive?.booleanOrNull != null
            else -> false
        }
        if (!valid) throw InvalidArguments("$key must be of type $type")
        field.range?.let { range ->
            if (primitive?.intOrNull?.let { it in range } != true) throw InvalidArguments("$key must be in $range")
        }
    }
}
