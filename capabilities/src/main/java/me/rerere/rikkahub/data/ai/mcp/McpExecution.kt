package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Duration.Companion.seconds

suspend fun Client.executeTool(toolName: String, args: JsonObject): CallToolResult =
    callTool(
        request = CallToolRequest(
            params = CallToolRequestParams(name = toolName, arguments = args),
        ),
        options = RequestOptions(timeout = 120.seconds),
    )

suspend fun CallToolResult.parts(
    convertImageContentToFilePart: suspend (ImageContent) -> UIMessagePart.Image,
): List<UIMessagePart> = content.map { content ->
    when (content) {
        is TextContent -> UIMessagePart.Text(content.text)
        is ImageContent -> convertImageContentToFilePart(content)
        else -> UIMessagePart.Text(JsonInstant.encodeToString(content))
    }
}
