package com.phoneuse.overlay

import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** Pixel coordinates inside the current usable display. Remember side and height across rotation. */
internal class ListeningBounds(val width: Int, val height: Int, density: Float) {
    val barWidth = min(width * .936f, 456 * density).roundToInt().coerceIn(1, width)
    val diameter = min(barWidth * 104f / 538f, height * .28f).roundToInt().coerceIn(1, min(width, height))
    private val inset = min(12 * density, diameter * .24f).roundToInt()
    val barX = (width - barWidth) / 2
    val bottom = y(height - diameter - inset)
    val targetSize = min(diameter * 1.5f, width * .4f).roundToInt()
    val targetX = (width - targetSize) / 2
    val targetY = (height - targetSize - diameter).coerceAtLeast(0)

    fun x(value: Int) = value.coerceIn(0, width - diameter)
    fun y(value: Int) = value.coerceIn(0, height - diameter)
    fun right(value: Int) = value + diameter / 2 >= width / 2
    fun docked(right: Boolean) = x(if (right) width - diameter - inset else inset)
    fun heightFraction(top: Int) = y(top).toFloat() / (height - diameter).coerceAtLeast(1)
    fun restored(fraction: Float) = y(((height - diameter) * fraction).roundToInt())
    fun overClose(x: Int, y: Int) = hypot(
        (x - targetX + (diameter - targetSize) * .5f),
        (y - targetY + (diameter - targetSize) * .5f),
    ) <= targetSize * .61f
}
