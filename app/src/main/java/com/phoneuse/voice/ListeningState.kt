package com.phoneuse.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.log10
import kotlin.math.sqrt

/** The accessibility service observes mode changes. Only the animated orb samples the level. */
internal enum class ListeningMode { HIDDEN, COMMAND, TASK, FOLLOW_UP, SPEAKING, MUTED }

internal object AlarmVoiceState {
    @Volatile var active = false
}

internal object ListeningState {
    private val current = MutableStateFlow(ListeningMode.HIDDEN)
    val mode = current.asStateFlow()
    @Volatile var level = 0f
        private set
    @Volatile var muted = false
        private set

    fun mute(value: Boolean) {
        muted = value
        if (value) show(ListeningMode.MUTED)
    }

    fun show(next: ListeningMode) {
        if (next != current.value) level = 0f
        current.value = next
    }

    fun reset() {
        muted = false
        level = 0f
        current.value = ListeningMode.HIDDEN
    }

    fun measure(samples: ShortArray, count: Int) {
        level = speechLevel(samples, count)
    }

    fun measureRms(rmsdB: Float) {
        level = rmsLevel(rmsdB)
    }
}

internal fun speechLevel(samples: ShortArray, count: Int): Float {
    if (count <= 0) return 0f
    var energy = 0.0
    for (i in 0 until count) {
        val sample = samples[i].toDouble()
        energy += sample * sample
    }
    val amplitude = sqrt(energy / count) / 32768.0
    if (amplitude < 0.003) return 0f
    return ((20 * log10(amplitude) + 50) / 32).coerceIn(0.0, 1.0).toFloat()
}
