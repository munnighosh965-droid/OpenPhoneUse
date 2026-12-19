package com.phoneuse.voice

import kotlin.math.sqrt

// Competing words reduce false wakes from similar sounds. Only an exact Jarvis can wake the mic.
internal const val WAKE_GRAMMAR =
    """["jarvis","service","services","harvest","travis","office","james","java","jar","charles","hello","yes sir","turn on the lights","[unk]"]"""

private val LEADING_WAKE = Regex("^(?:jarvis)(?:[\\s,.:;!?-]+|$)", RegexOption.IGNORE_CASE)
private val LEADING_REPLY = Regex("^(?:yes,?\\s*sir)(?:[\\s,.:;!?-]+|$)", RegexOption.IGNORE_CASE)
private val TRAILING_PUNCT = Regex("[.!?,:;\\s]+$")
private val OFFLINE_FILLERS = setOf(
    "uh", "um", "ah", "er", "eh", "oh", "huh", "hm", "hmm", "mm", "mhm",
    "the", "a", "an", "and", "or", "so", "but", "of", "to", "in",
)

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
        return cleanVoiceCommand(text)
    }
}

internal fun cleanVoiceCommand(raw: String): String? {
    var text = raw.trim()
    repeat(2) {
        text = text.replaceFirst(LEADING_WAKE, "").replaceFirst(LEADING_REPLY, "").trim()
    }
    if (text.isEmpty() || text.none { it.isLetterOrDigit() }) return null
    val normalized = text.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").replace(Regex("\\s+"), " ").trim()
    if (normalized.isEmpty() || normalized.equals("jarvis", ignoreCase = true) ||
        normalized.equals("yes sir", ignoreCase = true)
    ) {
        return null
    }
    return text
}

internal fun stopsListening(command: String): Boolean =
    command.trim().replace(TRAILING_PUNCT, "").equals("stop listening", ignoreCase = true)

private val STOP_TASK_COMMANDS = setOf(
    "stop", "cancel", "stop task", "cancel task", "stop working", "abort", "abort task",
    "중단", "멈춰", "작업 중단",
)

internal fun stopsRunningTask(command: String): Boolean =
    command.trim().replace(TRAILING_PUNCT, "").lowercase() in STOP_TASK_COMMANDS

internal fun pickVoiceCommand(candidates: List<String>, confidences: FloatArray? = null): String? {
    for (i in candidates.indices) {
        val score = confidences?.getOrNull(i)
        if (score != null && score >= 0f && score < 0.18f) continue
        val cleaned = cleanVoiceCommand(candidates[i]) ?: continue
        return cleaned
    }
    return null
}

internal fun rmsAmplitude(samples: ShortArray, count: Int): Double {
    if (count <= 0) return 0.0
    var sum = 0.0
    for (i in 0 until count) {
        val s = samples[i].toDouble()
        sum += s * s
    }
    return sqrt(sum / count) / 32768.0
}

/**
 * Adaptive energy gate for offline AudioRecord listening: tracks ambient room noise so quiet background
 * hums cannot pass as commands, while staying open briefly between syllables.
 */
internal class SpeechEnergyGate {
    private var noiseFloor = INITIAL_NOISE_FLOOR
    private var hangover = 0
    private var speechFrames = 0
    private var peakRms = 0.0

    fun observe(samples: ShortArray, count: Int): Boolean {
        val rms = rmsAmplitude(samples, count)
        val threshold = maxOf(MIN_SPEECH_RMS, noiseFloor * SNR_RATIO)
        val active = rms >= threshold
        if (active) {
            speechFrames++
            if (rms > peakRms) peakRms = rms
            hangover = HANGOVER_FRAMES
            return true
        }
        noiseFloor = (noiseFloor * 0.94 + rms * 0.06).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        if (hangover > 0) {
            hangover--
            return true
        }
        return false
    }

    fun hasRealSpeech(): Boolean = speechFrames >= MIN_SPEECH_FRAMES && peakRms >= MIN_PEAK_RMS

    fun resetUtterance() {
        hangover = 0
        speechFrames = 0
        peakRms = 0.0
    }

    private companion object {
        const val INITIAL_NOISE_FLOOR = 0.008
        const val MIN_NOISE_FLOOR = 0.002
        const val MAX_NOISE_FLOOR = 0.035
        const val MIN_SPEECH_RMS = 0.013
        const val MIN_PEAK_RMS = 0.017
        const val SNR_RATIO = 2.2
        const val HANGOVER_FRAMES = 7
        const val MIN_SPEECH_FRAMES = 3
    }
}

/**
 * Rejects offline hallucinations (like low-confidence filler words from background noise) while accepting
 * genuine spoken commands.
 */
internal fun evaluateOfflineTokens(
    text: String,
    wordConfidences: List<Double>,
    hasRealSpeech: Boolean,
): String? {
    if (!hasRealSpeech) return null
    val cleaned = cleanVoiceCommand(text) ?: return null
    val words = cleaned.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    if (words.size == 1 && words[0].lowercase() in OFFLINE_FILLERS) return null
    if (wordConfidences.isNotEmpty()) {
        val avg = wordConfidences.average()
        val threshold = when {
            stopsListening(cleaned) -> 0.50
            words.size <= 2 -> 0.68
            else -> 0.58
        }
        if (avg < threshold) return null
        if (words.size >= 3 && wordConfidences.count { it < 0.45 } > wordConfidences.size / 2) return null
    }
    return cleaned
}
