package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.isDebugDelegated
import me.rerere.rikkahub.data.ai.context.personalInput
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolField
import me.rerere.ai.core.typedTool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalDate
import kotlin.uuid.Uuid

/**
 * Tools that let the assistant query the user's past conversations on demand, instead of
 * statically injecting recent chats into the system prompt (which would break prompt caching).
 */
fun createConversationTools(
    conversationRepo: ConversationRepository,
    assistantId: Uuid,
): List<Tool> = listOf(
    Tool(
        name = "recent_chats",
        description = """
            List the user's recent conversations with you to understand their preferences and ongoing topics.
            Returns conversation titles and the date of last activity, ordered by pinned first then most recently updated.
            Use this when you need quick context about what the user has been discussing lately.
            Only titles and dates are returned; use `conversation_search` to look up the actual content.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of recent conversations to return (default: 10, max: 30)"
                        )
                    })
                }
            )
        },
        execute = {
            val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
            val recent = conversationRepo.getRecentConversations(
                assistantId = assistantId,
                limit = limit,
            )
            val payload = buildJsonArray {
                recent.forEach { conversation ->
                    add(buildJsonObject {
                        put("id", conversation.id.toString())
                        put("title", conversation.title.ifBlank { "Untitled" })
                        put("last_chat", conversation.updateAt.toLocalDate())
                    })
                }
            }
            listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
        }
    ),
    // 和 recent_chats 一样只查当前助手的对话，否则会搜到其他助手的私人聊天 (#2372)
    conversationSearchTool { query ->
        conversationRepo.searchMessagesForModel(query, setOf(assistantId))
    },
)

@Serializable
private data class ConversationSearchArgs(val query: String, val limit: Int? = null)

internal fun conversationSearchTool(search: suspend (query: String) -> List<MessageSearchResult>) = typedTool(
    name = "conversation_search",
    description = """
        Full-text search across the user's past conversations to recall specific information they mentioned before.
        Use focused keywords. Run multiple searches with different keywords if needed.
        Each result includes the conversation title, a snippet with matched keywords wrapped in [brackets], and the date.
    """.trimIndent(),
    serializer = ConversationSearchArgs.serializer(),
    fields = mapOf(
        "query" to ToolField("Keywords to search for in past conversation messages"),
        "limit" to ToolField("Maximum number of results to return (default: 15, max: 50)"),
    ),
    execute = { args ->
        val results = search(args.query).take((args.limit ?: 15).coerceIn(1, 50))
        val payload = buildJsonArray {
            results.forEach { result ->
                add(buildJsonObject {
                    put("conversation_id", result.conversationId)
                    put("title", result.title.ifBlank { "Untitled" })
                    put("snippet", result.snippet)
                    put("date", result.updateAt.toLocalDate())
                })
            }
        }
        listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
    }
)

private const val READ_DEFAULT_LIMIT = 20
private const val READ_MAX_LIMIT = 40
private const val READ_MESSAGE_LENGTH = 12_000

/** Preserve the positions printed in the transcript; a later, unfinished turn is NOT in this batch. */
internal class MemoryMaterial(val chat: Conversation, val messages: List<IndexedValue<UIMessage>>)

/** Only the batch admitted by the scheduler AND the transcript budget. Do not query the store
 * again by role, even for a manual run. The transcript is already loaded and branch-filtered. */
internal fun createMemoryConversationTools(
    sources: List<MemoryMaterial>,
    search: suspend (String, Set<Uuid>, Set<Uuid>) -> List<MessageSearchResult>,
): List<Tool> {
    val approved = sources.filter { it.chat.assistantId == it.chat.dataScopeId }.associateBy { it.chat.id }
    if (approved.isEmpty()) return emptyList()
    val roles = approved.values.mapTo(mutableSetOf()) { it.chat.assistantId }
    return listOf(
        conversationSearchTool { query ->
            search(query, roles, approved.keys).filter { hit ->
                val source = Uuid.parseOrNull(hit.conversationId)?.let(approved::get)
                source != null && source.messages.any { it.value.id.toString() == hit.messageId }
            }
        },
        Tool(
            name = "conversation_read",
            description = """
                Read the messages of one conversation in full, by position.
                Use it when a message you were given was cut off, or a search snippet needs its surrounding context.
                Positions are the #numbers shown next to each message.
            """.trimIndent(),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("conversation_id", buildJsonObject {
                            put("type", "string")
                            put("description", "Id of the conversation")
                        })
                        put("offset", buildJsonObject {
                            put("type", "integer")
                            put("description", "Position of the first message to return (default: 0)")
                        })
                        put("limit", buildJsonObject {
                            put("type", "integer")
                            put(
                                "description",
                                "Maximum number of messages to return (default: $READ_DEFAULT_LIMIT, max: $READ_MAX_LIMIT)"
                            )
                        })
                    },
                    required = listOf("conversation_id")
                )
            },
            execute = {
                val args = it.jsonObject
                val conversation = args["conversation_id"]?.jsonPrimitive?.contentOrNull
                    ?.let { id -> runCatching { Uuid.parse(id) }.getOrNull() }
                    ?.let(approved::get)
                    ?: error("conversation not found")
                val offset = (args["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
                val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: READ_DEFAULT_LIMIT).coerceIn(1, READ_MAX_LIMIT)
                val messages = conversation.messages
                val payload = buildJsonObject {
                    put("title", conversation.chat.title.ifBlank { "Untitled" })
                    put("total", messages.size)
                    put("messages", buildJsonArray {
                        messages.filter { it.index >= offset }.take(limit).forEach { (position, message) ->
                            add(buildJsonObject {
                                put("position", position)
                                put("role", message.role.name)
                                if (message.role == MessageRole.USER && !message.personalInput) {
                                    put("origin", if (message.isDebugDelegated) "delegated" else "runtime")
                                }
                                put("date", message.createdAt.date.toString())
                                put("text", message.toText().take(READ_MESSAGE_LENGTH))
                            })
                        }
                    })
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        ),
    )
}

/** 当前分支上用户和助手的消息，位置编号以这个列表为准 */
internal fun Conversation.dialogueMessages(): List<UIMessage> =
    ContextHistory(this).modelBranch.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
