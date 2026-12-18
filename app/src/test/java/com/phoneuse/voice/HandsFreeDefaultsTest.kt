package com.phoneuse.voice

import com.phoneuse.app.RunOutcome
import com.phoneuse.app.VoiceTurns
import org.junit.Assert.*
import org.junit.Test

class HandsFreeDefaultsTest {
    @Test fun startupRequiresAnEnabledPreferenceAndPermissionsAndHonorsStop() {
        assertEquals(MicStartup.OFFER, micStartup(null, true, false))
        assertEquals(MicStartup.OFFER, micStartup(null, false, false))
        assertEquals(MicStartup.RESTORE, micStartup(true, true, false))
        assertEquals(MicStartup.NONE, micStartup(true, false, false))
        assertEquals(MicStartup.NONE, micStartup(false, true, false))
        assertEquals(MicStartup.NONE, micStartup(true, true, true))
    }

    @Test fun gesturesAreConsumedOnlyOnceAndCannotSurviveInterruptions() {
        val wake = AssistantWake()
        assertFalse(wake.consume(0))
        wake.request(10)
        wake.request(20)
        assertTrue(wake.consume(50))
        assertFalse(wake.consume(51))
        wake.request(60)
        wake.clear()
        assertFalse(wake.consume(61))
        wake.request(100)
        assertFalse(wake.consume(15100))
    }

    @Test fun buttonStartsTheSameContinuousConversationAsJarvis() {
        assertTrue(DEFAULT_FOLLOW_UPS)
        for (button in listOf(true, false)) {
            val wake = AssistantWake()
            val voice = JarvisWake()
            val session = VoiceTurns.Session()
            val turns = VoiceTurns()
            val initial = CommandWindow(false)
            if (button) wake.request(100) else voice.keyword(100)
            if (wake.consume(110) || voice.confirm("jarvis", 1.0, 0.56, 600)) initial.afterReply(900)
            assertEquals("open maps", initial.command("open maps", 2000))
            repeat(4) {
                turns.start()
                assertNull(turns.conversation(session))
                turns.finish(session, 42L, RunOutcome.FINISHED, false)
                val next = CommandWindow(turns.conversation(session) != null)
                assertEquals("show satellite view", next.command("show satellite view", 60000L * (it + 1)))
                assertEquals(42L, turns.conversation(session))
            }
        }
    }
}
