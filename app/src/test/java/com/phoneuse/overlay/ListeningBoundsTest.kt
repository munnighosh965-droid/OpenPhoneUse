package com.phoneuse.overlay

import com.phoneuse.voice.speechLevel
import org.junit.Assert.*
import org.junit.Test

class ListeningBoundsTest {
    @Test fun fitsNarrowAndWidePhonesAndRestoresTheChosenEdge() {
        for ((width, height) in listOf(320 to 600, 576 to 1280, 1080 to 2200, 2200 to 1080, 1880 to 1640)) {
            val bounds = ListeningBounds(width, height, 2.75f)
            with(bounds) {
                assertTrue(barX >= 0 && barX + barWidth <= width)
                assertTrue(bottom + diameter <= height)
                assertEquals(0, x(-100))
                assertEquals(height - diameter, y(height + 50))
                assertFalse(right(docked(false)))
                assertTrue(right(docked(true)))
                assertTrue(overClose((width - diameter) / 2, targetY + (targetSize - diameter) / 2))
                assertFalse(overClose(docked(true), bottom))
                assertTrue(targetY >= 0 && targetY + targetSize <= height)
                assertEquals(height / 3, restored(heightFraction(height / 3)))
            }
        }
    }

    @Test fun levelIgnoresSilenceAndTracksVoiceWithoutIntegerOverflow() {
        assertEquals(0f, speechLevel(ShortArray(800), 800))
        assertEquals(0f, speechLevel(shortArrayOf(5, 7, Short.MAX_VALUE), 2))
        val normal = speechLevel(ShortArray(800) { 500 }, 800)
        assertTrue(normal in 0.1f..0.9f)
        assertEquals(1f, speechLevel(ShortArray(800) { Short.MIN_VALUE }, 800))
    }
}
