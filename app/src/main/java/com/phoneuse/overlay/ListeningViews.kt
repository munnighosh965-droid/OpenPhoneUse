package com.phoneuse.overlay

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import com.phoneuse.voice.ListeningMode
import com.phoneuse.voice.ListeningState
import kotlin.math.abs
import kotlin.math.sin

internal class ListeningOrb(context: Context, initialMode: ListeningMode) : View(context) {
    private val art = ListeningArt()
    private var mode = initialMode
    private var energy = 0f

    init {
        isFocusable = true
        updateDescription()
    }

    fun setMode(next: ListeningMode) {
        if (mode == next) return
        mode = next
        updateDescription()
        invalidate()
    }

    private fun updateDescription() {
        contentDescription = when (mode) {
            ListeningMode.TASK -> "Task running. Speak to follow up, tap to listen, or drag to move."
            ListeningMode.SPEAKING -> "Speaking reply. Tap to interrupt, or drag to move."
            ListeningMode.FOLLOW_UP -> "Listening for follow-up. Tap to listen, or drag to move."
            ListeningMode.MUTED -> "Microphone muted. Tap to resume, or drag to move."
            ListeningMode.COMMAND, ListeningMode.HIDDEN -> "Jarvis listening. Tap to listen, or drag to move."
        }
    }

    override fun onDraw(canvas: Canvas) {
        val time = (SystemClock.uptimeMillis() % 60000L) * .001f
        val phase = time * 1.98f
        val muted = mode == ListeningMode.MUTED
        val mic = ListeningState.level
        val floor = when (mode) {
            ListeningMode.TASK -> 0.14f + 0.06f * sin(time * 2.8f)
            ListeningMode.SPEAKING -> 0.24f + 0.16f * abs(sin(time * 4.5f))
            else -> 0f
        }
        val target = maxOf(mic, floor)
        energy += (target - energy) * if (target > energy) .56f else .17f
        art.orb(canvas, width.toFloat(), height.toFloat(), phase, energy, muted)
        if (!muted && isAttachedToWindow) postInvalidateDelayed(if (energy > .05f) 24L else 45L)
    }
}
