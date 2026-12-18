package com.phoneuse.app

import org.junit.Assert.*
import org.junit.Test

class VoiceTurnsTest {
    private val turns = VoiceTurns()
    private val mic = VoiceTurns.Session()

    @Test fun continuesEachCompletedTaskInItsOwnChat() {
        repeat(4) {
            turns.start()
            assertNull(turns.conversation(mic))
            turns.finish(mic, 72L, RunOutcome.FINISHED, interrupted = false)
            assertEquals(72L, turns.conversation(mic))
        }
        turns.start()
        turns.finish(mic, 81L, RunOutcome.FINISHED, interrupted = false)
        assertEquals(81L, turns.conversation(mic))
    }

    @Test fun unrelatedTasksAndNewMicSessionsCannotInheritTheConversation() {
        turns.finish(mic, 72L, RunOutcome.FINISHED, false)
        assertNull(turns.conversation(VoiceTurns.Session()))
        turns.start()
        turns.finish(null, 91L, RunOutcome.FINISHED, false)
        assertNull(turns.conversation(mic))
    }

    @Test fun onlySuccessAllowsDirectSpeech() {
        for (outcome in RunOutcome.entries) {
            turns.finish(mic, 1L, outcome, interrupted = true)
            assertNull(turns.conversation(mic))
            if (outcome != RunOutcome.FINISHED) {
                turns.finish(mic, 1L, outcome, interrupted = false)
                assertNull(turns.conversation(mic))
            }
        }
        turns.finish(mic, null, RunOutcome.FINISHED, false)
        assertNull(turns.conversation(mic))
    }
}
