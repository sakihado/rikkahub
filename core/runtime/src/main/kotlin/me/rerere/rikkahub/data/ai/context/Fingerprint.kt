package me.rerere.rikkahub.data.ai.context

import java.security.MessageDigest

/** Existing persisted call and context keys use the first 128 bits. */
fun fingerprint(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
