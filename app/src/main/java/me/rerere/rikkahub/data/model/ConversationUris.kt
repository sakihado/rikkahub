package me.rerere.rikkahub.data.model

import android.net.Uri
import androidx.core.net.toUri

internal val Conversation.files: List<Uri>
    get() = storedFileUrls().map { it.toUri() }
