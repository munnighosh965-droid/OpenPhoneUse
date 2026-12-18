package com.phoneuse.overlay

import android.graphics.*
import kotlin.math.sin

internal enum class VoiceButton(val label: String) {
    NEW("New voice conversation"), OPEN("Open chat"), MUTE("Mute microphone"),
    RESUME("Resume microphone"), CLOSE("Stop listening"),
}

/** Normalized 100 by 100 drawing space. Reuse the brushes across frames, even during a drag. */
internal class ListeningArt {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val clip = Path()
    private val tile = Shader.TileMode.CLAMP
    private val glass = RadialGradient(50f, 43f, 60f,
        intArrayOf(0xff090910.toInt(), 0xff0c0b15.toInt(), 0xff191929.toInt(), 0xff3b3c57.toInt()),
        floatArrayOf(0f, .61f, .85f, 1f), tile)
    private val base = LinearGradient(0f, 0f, 0f, 100f,
        intArrayOf(0xff101114.toInt(), 0xff11131b.toInt(), 0xff182442.toInt(), 0xff285bac.toInt(), 0xff528aff.toInt()),
        floatArrayOf(0f, .33f, .62f, .85f, 1f), tile)
    private val edge = LinearGradient(0f, 0f, 0f, 100f,
        intArrayOf(0x15ffffff, 0x00ffffff, 0x98ccecff.toInt()), floatArrayOf(0f, .55f, 1f), tile)
    private val blue = plume(0xff2466ff.toInt())
    private val ice = plume(0xff94eaff.toInt())
    private val white = plume(0xffecf7ff.toInt())
    private val violet = plume(0xff8674ff.toInt())
    private val muted = LinearGradient(0f, 0f, 0f, 100f, 0xff151622.toInt(), 0xff51586e.toInt(), tile)

    private fun plume(color: Int) = RadialGradient(0f, 0f, 1f, color, color and 0xffffff, tile)

    private fun Canvas.cloud(shader: Shader, x: Float, y: Float, w: Float, h: Float, opacity: Float) {
        save()
        translate(x, y)
        scale(w, h)
        fill.shader = shader
        fill.alpha = (255 * opacity).toInt().coerceIn(0, 255)
        drawCircle(0f, 0f, 1f, fill)
        restore()
    }

    /** The glow rolls across the lower rim. Its height and highlights follow the real mic level. */
    fun orb(canvas: Canvas, width: Float, height: Float, phase: Float, level: Float, paused: Boolean) {
        val energy = level.coerceIn(0f, 1f)
        val sway = sin(phase)
        val rise = sin(phase * 1.36f)
        val radius = height * .5f
        clip.rewind()
        clip.addRoundRect(0f, 0f, width, height, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        canvas.scale(width / 100, height / 100)
        fill.alpha = 255
        fill.shader = if (paused) muted else base
        canvas.drawRect(0f, 0f, 100f, 100f, fill)
        if (!paused) {
            canvas.cloud(blue, 51f + sway * 32, 106f - energy * 17, 82f, 49f + rise * 5, .9f)
            canvas.cloud(violet, 42f - sway * 34, 107f - energy * 8, 49f, 32f + energy * 9, .6f)
            canvas.cloud(ice, 63f + rise * 34, 106f - energy * 16, 46f, 31f + 16 * energy, .64f)
            canvas.cloud(white, 47f - sway * 17, 110f - 27 * energy, 55f, 29f + energy * 13, .22f + .78f * energy)
            canvas.cloud(white, 31f + rise * 19, 100f - energy * 20, 29f, 22f + 11f * energy, energy * .83f)
        }
        stroke.shader = edge
        stroke.strokeWidth = 1.4f
        stroke.alpha = 255
        canvas.drawRoundRect(.4f, .4f, 99.6f, 99.6f, 49.5f * height / width, 49.5f, stroke)
        canvas.restore()
    }

    fun button(canvas: Canvas, size: Float, icon: VoiceButton, pressed: Boolean, target: Boolean = false) {
        canvas.save()
        canvas.scale(size / 100f, size / 100f)
        fill.alpha = 255
        fill.shader = if (target) null else glass
        if (target) fill.color = if (pressed) 0xff924356.toInt() else 0xff465e93.toInt()
        canvas.drawCircle(50f, 50f, 49.5f, fill)
        if (pressed && !target) {
            fill.shader = null
            fill.color = 0x304c91ff
            canvas.drawCircle(50f, 50f, 49f, fill)
        }
        stroke.shader = null
        stroke.color = 0xffe3e3eb.toInt()
        stroke.strokeWidth = 3.5f
        fun line(x: Int, y: Int, xx: Int, yy: Int) = canvas.drawLine(x.toFloat(), y.toFloat(), xx.toFloat(), yy.toFloat(), stroke)
        when (icon) {
            VoiceButton.NEW -> { line(31, 50, 69, 50); line(50, 31, 50, 69) }
            VoiceButton.OPEN -> {
                canvas.drawRoundRect(29f, 33f, 71f, 67f, 8f, 8f, stroke)
                line(50, 58, 50, 42)
                line(42, 50, 50, 42)
                line(50, 42, 58, 50)
            }
            VoiceButton.MUTE, VoiceButton.RESUME -> {
                canvas.drawRoundRect(43f, 30f, 57f, 53f, 7f, 7f, stroke)
                canvas.drawArc(35f, 31f, 65f, 61f, 0f, 180f, false, stroke)
                line(50, 61, 50, 69)
                if (icon == VoiceButton.RESUME) {
                    stroke.color = 0xff0c0b15.toInt()
                    stroke.strokeWidth = 9f
                    line(31, 31, 69, 69)
                    stroke.color = 0xffff9da8.toInt()
                    stroke.strokeWidth = 4f
                    line(31, 31, 69, 69)
                }
            }
            VoiceButton.CLOSE -> {
                if (target) stroke.strokeWidth = 2.4f
                val inset = if (target) 43 else 37
                line(inset, inset, 100 - inset, 100 - inset)
                line(100 - inset, inset, inset, 100 - inset)
            }
        }
        canvas.restore()
    }
}
