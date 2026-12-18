package com.phoneuse.voice

/** Require the wake phrase and task together. Never arm the next bystander's sentence. */
internal fun handsFreeCommand(transcript: String): String? {
    val words = transcript.trim()
    val prefix = listOf("ok computer ", "okay computer ").firstOrNull { words.startsWith(it, ignoreCase = true) } ?: return null
    return words.drop(prefix.length).trim().ifEmpty { null }
}
