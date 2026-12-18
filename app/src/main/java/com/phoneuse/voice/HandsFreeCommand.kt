package com.phoneuse.voice

// Competing words reduce false wakes from similar sounds. Only an exact Jarvis can wake the mic.
internal const val WAKE_GRAMMAR =
    """["jarvis","service","services","harvest","travis","office","james","java","jar","charles","hello","yes sir","turn on the lights","[unk]"]"""

internal class JarvisWake {
    private var candidate = false

    /** Confirm with the next 50 ms audio frame, without waiting for end-of-speech. */
    fun detected(text: String, final: Boolean): Boolean {
        val match = text.trim().equals("jarvis", ignoreCase = true)
        val wake = match && (candidate || final)
        candidate = match && !wake && !final
        return wake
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
