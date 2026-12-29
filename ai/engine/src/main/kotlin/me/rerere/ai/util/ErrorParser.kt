package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class HttpException(
    message: String,
    val code: String? = null,
    // Observed HTTP status (including 200 with an explicit provider rejection), independent of the provider's own error code above.
    val rawHttpStatus: Int? = null,
) : RuntimeException(message)

// Exclude output limits, rate limits, local validation and generic 400s. Non-streaming adapters
// report the HTTP status and body together; SSE adapters already extract the error detail.
private val inputLimit = Regex(
    "context_length_exceeded|input_too_long|prompt is too long|your input exceeds the context window|" +
        "maximum context length is .{1,60}tokens|input token count.{0,60}exceeds the maximum",
    RegexOption.IGNORE_CASE,
)

internal fun Throwable.isInputRejection(): Boolean {
    val detail = message.orEmpty()
    if (this is HttpException) {
        if (rawHttpStatus != null && rawHttpStatus != 200 && rawHttpStatus != 400 && rawHttpStatus != 422) return false
        return code == "context_length_exceeded" || code == "input_too_long" || inputLimit.containsMatchIn(detail)
    }
    return this::class == Exception::class && (detail.startsWith("Failed to get response: 400 ") ||
        detail.startsWith("Failed to get response: 422 ") || detail.startsWith("The input token count")) &&
        inputLimit.containsMatchIn(detail)
}

fun JsonElement.parseErrorDetail(): HttpException {
    return when (this) {
        is JsonObject -> {
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null && this[it] !is JsonNull }
            val code = (this["code"] as? JsonPrimitive)?.contentOrNull

            if (foundField != null) {
                // 递归解析找到的字段值
                val detail = this[foundField]!!.parseErrorDetail()
                if (code == null || detail.code != null) detail else HttpException(detail.message.orEmpty(), code)
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this), code)
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array")
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail()
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容
            HttpException(this.jsonPrimitive.content)
        }

        else -> {
            // 其他情况，序列化整个元素
            HttpException(Json.encodeToString(JsonElement.serializer(), this))
        }
    }
}
