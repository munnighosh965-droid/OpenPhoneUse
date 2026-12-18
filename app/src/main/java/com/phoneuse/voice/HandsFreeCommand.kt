package com.phoneuse.voice

private val wakePhrase = Regex("^ok(?:ay)? computer(?:\\s+|$)", RegexOption.IGNORE_CASE)

/** A wake phrase alone never authorizes the next utterance. */
internal fun handsFreeCommand(transcript: String, followUp: Boolean = false): String? {
    val words = transcript.trim()
    val prefix = wakePhrase.find(words)
    if (prefix == null && !followUp) return null
    return words.drop(prefix?.value?.length ?: 0).trim().ifEmpty { null }
}

internal fun stopsListening(command: String) = command.equals("stop listening", ignoreCase = true)
