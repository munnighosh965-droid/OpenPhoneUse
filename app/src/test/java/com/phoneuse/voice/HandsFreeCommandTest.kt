package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class HandsFreeCommandTest {
    @Test fun stripsWakePhraseFromEachCommand() {
        assertEquals("open maps", handsFreeCommand(" ok computer open maps "))
        assertEquals("call Sam", handsFreeCommand("Okay Computer  call Sam"))
    }

    @Test fun ignoresBackgroundSpeechAndStandaloneWakePhrases() {
        for (words in listOf("", "ok computer", "open maps", "say ok computer open maps", "ok computers call Sam")) {
            assertNull(handsFreeCommand(words))
        }
    }

    @Test fun acceptsRepeatedDirectionsOnlyDuringFollowUps() {
        for (words in listOf("zoom in", "now show satellite view", "go back")) {
            assertNull(handsFreeCommand(words))
            assertEquals(words, handsFreeCommand(words, followUp = true))
        }
        assertEquals("go back", handsFreeCommand("okay computer go back", followUp = true))
        for (words in listOf("", " ", "OK Computer", "okay computer ")) {
            assertNull(handsFreeCommand(words, followUp = true))
        }
    }

    @Test fun onlyAnExactStopCommandEndsListening() {
        assertTrue(stopsListening("Stop listening"))
        assertTrue(stopsListening(handsFreeCommand("OK computer stop listening")!!))
        assertFalse(stopsListening("when should I stop listening"))
    }
}
