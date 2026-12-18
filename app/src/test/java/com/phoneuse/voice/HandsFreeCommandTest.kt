package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class HandsFreeCommandTest {
    @Test fun bothEnginesMustAgreeOnOneFinalWord() {
        val wake = JarvisWake()
        repeat(3) { assertFalse(wake.confirm("jarvis", 1.0, 0.60, 900)) }
        wake.keyword(1000)
        assertTrue(wake.confirm("Jarvis", 0.99, 0.55, 1410))
        assertFalse(wake.confirm("Jarvis", 0.99, 0.55, 1510))
    }

    @Test fun rejectsLookalikesUncertainSpeechAndStaleOrReusedHits() {
        val wake = JarvisWake()
        for (words in listOf("", "ok computer", "service", "jar", "hey jarvis", "harvest", "[unk]")) {
            wake.keyword(100)
            assertFalse(wake.confirm(words, 1.0, 0.55, 210))
            assertFalse(wake.confirm("jarvis", 1.0, 0.55, 220))
        }
        wake.keyword(500)
        assertFalse(wake.confirm("jarvis", 1.0, 0.55, 1900))
        wake.keyword(500)
        assertFalse(wake.confirm("jarvis", 0.85, 0.55, 800))
        for (length in listOf(0.0, 0.20, 2.0, Double.NaN)) {
            wake.keyword(500)
            assertFalse(wake.confirm("jarvis", 1.0, length, 800))
        }
    }

    @Test fun replyOpensOneBoundedWindowAndDoesNotBecomeACommand() {
        val window = CommandWindow(false)
        assertNull(window.command("open maps", 50))
        window.afterReply(100)
        for (words in listOf("Yes sir", "", "Jarvis", "   ")) assertNull(window.command(words, 110))
        assertEquals("open maps", window.command("open maps", 200))
        assertNull(window.command("open maps", 12100))
        window.afterReply(15000)
        assertEquals("go back", window.command("go back", 16000))
    }

    @Test fun followUpsRemainAvailableWithoutAnotherWakeWord() {
        val window = CommandWindow(true)
        assertEquals("zoom in", window.command("zoom in", 1))
        window.afterReply(100)
        assertEquals("go back", window.command("Jarvis go back", 90000))
        assertTrue(stopsListening("Stop listening"))
        assertFalse(stopsListening("when should I stop listening"))
    }
}
