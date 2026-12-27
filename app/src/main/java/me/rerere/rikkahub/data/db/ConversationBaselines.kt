package me.rerere.rikkahub.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsRecovery
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.storedConfig
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.rikkahub.service.ChatDraftManager
import me.rerere.rikkahub.service.LegacyDraft
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.uuid.Uuid

/** Local receipt, never imported with settings. A restored database always gets its own pass. */
internal val Context.baselineReceipt get() = File(noBackupFilesDir, "conversation-baselines-v2")

/** Only at startup, after restore and before settings or sessions are published. */
internal suspend fun Context.freezeConversationBaselines(settings: Settings) = withContext(Dispatchers.IO) {
    if (baselineReceipt.isFile) return@withContext
    // prepare() protects the pre-restore bytes. Also protect the imported values before edits,
    // using the same private rotation rather than a second store of possible credentials.
    if (settings.assistants.any { it.customHeaders.isNotEmpty() || it.customBodies.isNotEmpty() }) {
        SettingsRecovery(this@freezeConversationBaselines).snapshot()
    }
    val drafts = ChatDraftManager(File(filesDir, CHAT_DRAFTS_FILE), this).legacyDrafts()
    if (drafts.isNotEmpty() || !Files.notExists(getDatabasePath(SQLiteConfiguration.DATABASE_NAME).toPath(), NOFOLLOW_LINKS)) {
        val room = AppDatabaseFactory.create(this@freezeConversationBaselines)
        try {
            room.openHelper.writableDatabase.freezeConversationBaselines(settings, drafts)
        } finally {
            room.close()
        }
    }
    // A crash before this line only repeats the idempotent pass. No marker on failed writes.
    baselineReceipt.createNewFile()
    Unit
}

/** Never load nodes, context or attachments, and never persist a new conversation's starter messages here. */
internal fun SupportSQLiteDatabase.freezeConversationBaselines(settings: Settings, drafts: List<LegacyDraft>) {
    beginTransaction()
    try {
        // A v1 new: slot has no header. Reserve the same ID as migrateLegacy, which still owns the
        // text/attachment move. An interrupted import or a newer header always wins over this insert.
        for (draft in drafts) {
            execSQL(
                """INSERT OR IGNORE INTO ConversationEntity (id, assistant_id, data_scope_id, title, nodes, create_at, update_at)
                   VALUES (?, ?, ?, '', '[]', ?, ?)""",
                arrayOf<Any>(draft.id.toString(), draft.preset.toString(), draft.preset.toString(), draft.updatedAt, draft.updatedAt),
            )
        }
        // K06A recorded the entry ID, but only remembered first sends also carried the
        // connection ID. Pin independent connections still identifiable at upgrade once.
        // Never consult a replacement preset to infer an earlier route or rewrite an existing pin.
        val connections = settings.providers.flatMap { it.models }.mapNotNull { model ->
            model.providerOverwrite?.let { model.id to it.id }
        }.toMap()
        val legacyDrafts = drafts.associate { it.id to it.preset }
        var after = ""
        do {
            val previous = after
            val page = query(
                """SELECT id, assistant_id, config, original_config, custom_system_prompt
                   FROM ConversationEntity WHERE id > ? ORDER BY id LIMIT 64""",
                arrayOf(after),
            ).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        after = rows.getString(0)
                        val id = Uuid.parseOrNull(after) ?: continue
                        val preset = Uuid.parseOrNull(rows.getString(1)) ?: continue
                        val raw = rows.getString(2)
                        val chat = Conversation.ofId(id, preset).copy(
                            config = storedConfig(raw, rows.getString(3)),
                            customSystemPrompt = rows.getString(4).ifEmpty { null },
                        )
                        val bound = chat.bindConfig(settings)
                        val config = checkNotNull(bound.config)
                        val next = if (config.bindingProblem != null) config else {
                            val o = config.overrides
                            val defaults = config.defaults
                            config.copy(
                                initialProviderId = config.initialProviderId ?: connections[config.chatModelId],
                                pendingFirstSend = config.pendingFirstSend || (raw.isEmpty() && legacyDrafts[id] == preset),
                                defaults = defaults?.copy(delegateProviderId = defaults.delegateProviderId ?: connections[defaults.delegateModel]),
                                overrides = o.copy(
                                    providerId = o.providerId ?: connections[o.model],
                                    target = o.target?.let { it.copy(providerId = it.providerId ?: connections[it.id]) },
                                ),
                            )
                        }
                        if (bound !== chat || config != next) add(after to bound.copy(config = next))
                    }
                }
            }
            for ((id, bound) in page) {
                // The transaction owns these headers. Keep earlier before-images (schema 39) intact.
                execSQL(
                    """UPDATE ConversationEntity SET original_config = COALESCE(original_config, config),
                       mode_injection_ids = CASE WHEN config = '' AND mode_injection_ids = '[]' THEN ? ELSE mode_injection_ids END,
                       lorebook_ids = CASE WHEN config = '' AND lorebook_ids = '[]' THEN ? ELSE lorebook_ids END,
                       data_scope_id = CASE WHEN ? THEN NULL ELSE data_scope_id END, config = ? WHERE id = ?""",
                    arrayOf<Any>(JsonInstant.encodeToString(bound.modeInjectionIds), JsonInstant.encodeToString(bound.lorebookIds),
                        if (bound.dataScopeId == null) 1 else 0, bound.storedConfig(), id),
                )
            }
        } while (after != previous)
        setTransactionSuccessful()
    } finally {
        endTransaction()
    }
}
