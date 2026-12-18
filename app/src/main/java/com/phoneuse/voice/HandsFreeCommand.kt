package com.phoneuse.voice

// Competing words reduce false wakes from similar sounds. Only an exact Jarvis can wake the mic.
internal const val WAKE_GRAMMAR =
    """["jarvis","service","services","harvest","travis","office","james","java","jar","charles","hello","yes sir","turn on the lights","[unk]"]"""

internal class JarvisWake {
    private var keywordAt: Long? = null

    fun keyword(now: Long) {
        keywordAt = now
    }

    /** A keyword hit is consumed by exactly one final utterance, even if that utterance is rejected. */
    fun confirm(text: String, confidence: Double, duration: Double, now: Long): Boolean {
        val hit = keywordAt
        keywordAt = null
        return hit != null && now - hit in 0L..1200L && text.trim().equals("jarvis", true) &&
            confidence >= 0.92 && duration in 0.30..1.40
    }
}

internal class CommandWindow(private val followUp: Boolean) {
    private var until = 0L

    fun afterReply(nowMs: Long) {
        until = nowMs + 12_000L
    }

    fun listening(nowMs: Long) = followUp || nowMs < until

    fun command(text: String, nowMs: Long): String? {
        if (!listening(nowMs)) return null
        val words = text.trim().replaceFirst(Regex("^jarvis(?:\\s+|$)", RegexOption.IGNORE_CASE), "").trim()
        return words.takeUnless { it.isEmpty() || it.equals("yes sir", ignoreCase = true) }
    }
}

internal fun stopsListening(command: String) = command.equals("stop listening", ignoreCase = true)
