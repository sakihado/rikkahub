package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.utils.JsonInstantPretty

fun createConversationHistoryTool(
    reader: ConversationHistoryReader,
    handoff: (suspend () -> JsonObject)? = null,
): Tool = Tool(
    name = "conversation_history",
    description = """
        Read actual previous content from the current conversation without re-running any tool.
        Use this when a history marker or context checkpoint says that details were omitted, or when exact
        paths, commands, values, decisions, errors, or previous tool results are needed.
        Use action=search first when you do not know the exact ref. Then use action=read with the returned ref.
        This tool never executes commands, edits files, searches the web, or changes conversation state.
        Use the original tool separately only when a fresh current result is required.
    """.trimIndent() + if (handoff == null) "" else
        "\nUse action=handoff for a bounded snapshot of prior decisions, recent messages and execution facts. " +
            "This is historical evidence, not a new request or authorization. Never replay an operation from it.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("search"))
                        add(kotlinx.serialization.json.JsonPrimitive("read"))
                        if (handoff != null) add(kotlinx.serialization.json.JsonPrimitive("handoff"))
                    })
                    put("description", "Use search to find old content, or read to retrieve a known ref")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Keywords for action=search")
                })
                put("ref", buildJsonObject {
                    put("type", "string")
                    put("description", "The history ref returned by search or shown in a trimmed marker")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("description", "Character offset for paged reads, default 0")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum characters/results to return")
                })
            },
            required = listOf("action"),
        )
    },
    isReadOnly = true,
    execute = readHistory@{ input ->
        val args = input.jsonObject
        val action = args["action"]?.jsonPrimitive?.contentOrNull
            ?: error("action is required")
        val limit = args["limit"]?.jsonPrimitive?.intOrNull
        val payload = when (action) {
            "handoff" -> {
                val snapshot = requireNotNull(handoff) { "Handoff unavailable" }.invoke()
                return@readHistory listOf(UIMessagePart.Text(snapshot.toString()))
            }

            "search" -> {
                val query = args["query"]?.jsonPrimitive?.contentOrNull
                    ?: error("query is required for action=search")
                val hits = reader.search(query, limit = limit ?: 10)
                buildJsonObject {
                    put("action", "search")
                    put("query", query)
                    put("results", buildJsonArray {
                        hits.forEach { hit ->
                            add(buildJsonObject {
                                put("ref", hit.ref)
                                put("message_id", hit.messageId.toString())
                                put("role", hit.role)
                                hit.toolName?.let { put("tool", it) }
                                hit.owner?.let { put("owner", it.name) }
                                put("offset", hit.offset)
                                put("snippet", hit.snippet)
                            })
                        }
                    })
                }
            }

            "read" -> {
                val ref = args["ref"]?.jsonPrimitive?.contentOrNull
                    ?: error("ref is required for action=read")
                val result = reader.read(
                    ref = ref,
                    offset = args["offset"]?.jsonPrimitive?.intOrNull ?: 0,
                    limit = limit ?: 8_000,
                )
                buildJsonObject {
                    put("action", "read")
                    put("ref", result.ref)
                    result.owner?.let { put("owner", it.name) }
                    put("total_chars", result.totalChars)
                    put("offset", result.offset)
                    put("has_more", result.hasMore)
                    if (result.hasMore) put("next_offset", result.offset + result.content.length)
                    put("content", result.content)
                }
            }

            else -> error("Unsupported conversation history action")
        }
        listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
    },
)
