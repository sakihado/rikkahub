package me.rerere.rikkahub.data.db

import android.content.Context
import me.rerere.rikkahub.data.datastore.ConversationReferences
import java.io.File

internal fun Context.conversationReferences(staged: File? = null) = ConversationReferences { visit ->
    visitConversationReferences(staged, visit)
}
