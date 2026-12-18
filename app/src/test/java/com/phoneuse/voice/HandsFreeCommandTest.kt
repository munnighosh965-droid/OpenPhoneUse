package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class HandsFreeCommandTest {
    @Test fun stripsWakePhraseFromEachCommand() {
        assertEquals("open maps", handsFreeCommand(" hey phone open maps "))
        assertEquals("call Sam", handsFreeCommand("Hey Phone  call Sam"))
    }

    @Test fun ignoresBackgroundSpeechAndStandaloneWakePhrases() {
        for (words in listOf("", "hey phone", "open maps", "say hey phone open maps", "hey phones call Sam")) {
            assertNull(handsFreeCommand(words))
        }
    }
}
