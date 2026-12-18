package com.phoneuse.overlay

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.phoneuse.voice.ListeningMode
import com.phoneuse.voice.ListeningState
import kotlin.math.min
import kotlin.math.sin

internal class VoiceControl(context: Context, val icon: VoiceButton, private val target: Boolean = false) : View(context) {
    private val art = ListeningArt()
    init {
        contentDescription = icon.label
        isFocusable = !target
    }

    override fun onDraw(canvas: Canvas) {
        val size = min(width.toFloat() * if (target) 1f else .866f, height.toFloat())
        canvas.save()
        canvas.translate((width - size) / 2, (height - size) / 2)
        art.button(canvas, size, icon, isPressed, target)
        canvas.restore()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }
}

internal class ListeningOrb(context: Context, private val compact: Boolean, private val mode: ListeningMode) : View(context) {
    private val art = ListeningArt()
    private var energy = 0f
    init {
        contentDescription = when {
            compact -> "Jarvis listening. Tap for controls or drag to move."
            mode == ListeningMode.MUTED -> "Microphone muted. Tap to resume."
            mode == ListeningMode.REPLY -> "Jarvis responding"
            else -> "Jarvis listening. Tap to minimize."
        }
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        val time = (SystemClock.uptimeMillis() % 60000L) * .001f
        val phase = time * 1.98f
        val muted = mode == ListeningMode.MUTED
        val target = if (mode == ListeningMode.REPLY) .75f + .24f * sin(phase * 6) else ListeningState.level
        energy += (target - energy) * if (target > energy) .56f else .17f
        val w = if (compact) width.toFloat() else width * .933f
        canvas.save()
        canvas.translate((width - w) / 2, 0f)
        art.orb(canvas, w, height.toFloat(), phase, energy, muted)
        canvas.restore()
        if (!muted && isAttachedToWindow) postInvalidateDelayed(if (energy > .05f) 24L else 45L)
    }
}

internal class ListeningBar(
    context: Context,
    mode: ListeningMode,
    onButton: (VoiceButton) -> Unit,
    minimize: () -> Unit,
) : LinearLayout(context) {
    init {
        orientation = HORIZONTAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        gravity = Gravity.CENTER_VERTICAL
        fun add(icon: VoiceButton) {
            val button = VoiceControl(context, icon)
            button.setOnClickListener { onButton(icon) }
            addView(button, LayoutParams(0, LayoutParams.MATCH_PARENT, 90f))
        }
        add(VoiceButton.NEW)
        add(VoiceButton.OPEN)
        val orb = ListeningOrb(context, false, mode)
        orb.setOnClickListener {
            if (mode == ListeningMode.MUTED) onButton(VoiceButton.RESUME) else minimize()
        }
        addView(orb, LayoutParams(0, LayoutParams.MATCH_PARENT, 178f))
        add(if (mode == ListeningMode.MUTED) VoiceButton.RESUME else VoiceButton.MUTE)
        add(VoiceButton.CLOSE)
    }
}
