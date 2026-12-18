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
}
