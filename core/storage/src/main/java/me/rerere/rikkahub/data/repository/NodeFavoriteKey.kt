package me.rerere.rikkahub.data.repository

/** Same key for explicit favorite actions and transactional removal with a message node. */
fun nodeFavoriteKey(conversationId: String, nodeId: String): String = "node:$conversationId:$nodeId"
