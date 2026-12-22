package me.rerere.rikkahub.data.db

import android.content.Context
import me.rerere.rikkahub.data.datastore.ConversationReferences
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Lazy: normal startup never opens the database here. Reads committed WAL data without starting Room. */
internal fun Context.conversationReferences(staged: File? = null) = ConversationReferences { visit ->
    val file = staged ?: getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
    if (staged == null && Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return@ConversationReferences
    SQLiteConfiguration.openReadOnly(this, file).use { db ->
        db.query(conversationReferencesQuery(db.version)).use { rows ->
            while (rows.moveToNext()) visit(rows.getString(0), rows.getString(1))
        }
    }
}

// Same defaults as the Room migrations introducing these columns in schemas 5 and 27.
internal fun conversationReferencesQuery(version: Int): String {
    require(version > 0)
    val assistant = if (version >= 5) "assistant_id" else "'$DEFAULT_ASSISTANT_ID'"
    val config = if (version >= 27) "config" else "''"
    return "SELECT $assistant, $config FROM ConversationEntity"
}
