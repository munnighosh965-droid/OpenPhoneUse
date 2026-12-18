package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class HandsFreeCommandTest {
    @Test fun wakesOnStablePartialBeforeEndOfSpeech() {
        val wake = JarvisWake()
        assertFalse(wake.detected("jarvis", false))
        assertTrue(wake.detected("Jarvis", false))
        assertTrue(JarvisWake().detected("jarvis", true))
    }

    @Test fun rejectsLookalikesOldPhraseAndRevisedPartial() {
        val wake = JarvisWake()
        for (words in listOf("", "ok computer", "service", "jar", "hey jarvis", "harvest", "[unk]")) {
            assertFalse(wake.detected("jarvis", false))
            assertFalse(wake.detected(words, true))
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
