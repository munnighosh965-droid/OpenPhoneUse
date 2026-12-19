package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt
import kotlin.math.sin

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
        for (words in listOf("Yes sir", "Yes, sir.", "", "Jarvis", "Jarvis,", "   ")) assertNull(window.command(words, 110))
        assertEquals("open maps", window.command("open maps", 200))
        assertEquals("open Maps.", window.command("Jarvis, open Maps.", 210))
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
        assertTrue(stopsListening("Stop listening."))
        assertFalse(stopsListening("when should I stop listening"))
    }

    @Test fun platformCandidatePickerSkipsEchoAndLowConfidenceNoise() {
        assertEquals("open WhatsApp", pickVoiceCommand(listOf("Yes, sir.", "open WhatsApp"), floatArrayOf(0.95f, 0.88f)))
        assertEquals("scroll down", pickVoiceCommand(listOf("uh", "scroll down"), floatArrayOf(0.08f, 0.90f)))
        assertNull(pickVoiceCommand(listOf("mumble"), floatArrayOf(0.10f)))
        assertEquals("check weather", pickVoiceCommand(listOf("Jarvis, check weather"), null))
    }

    @Test fun offlineGateAndConfidenceFilterRejectAmbientNoiseHallucinations() {
        val gate = SpeechEnergyGate()
        val quiet = ShortArray(800) { 60 }
        repeat(10) { assertFalse(gate.observe(quiet, quiet.size)) }
        assertFalse(gate.hasRealSpeech())
        assertNull(evaluateOfflineTokens("or when you do", listOf(0.9, 0.9, 0.9, 0.9), gate.hasRealSpeech()))

        val voice = ShortArray(800) { i -> (3200 * sin(i * 0.25)).roundToInt().toShort() }
        repeat(4) { assertTrue(gate.observe(voice, voice.size)) }
        assertTrue(gate.hasRealSpeech())

        assertNull(evaluateOfflineTokens("or when you do", listOf(0.41, 0.38, 0.44, 0.52), hasRealSpeech = true))
        assertNull(evaluateOfflineTokens("uh", listOf(0.95), hasRealSpeech = true))
        assertEquals("open maps", evaluateOfflineTokens("open maps", listOf(0.88, 0.91), hasRealSpeech = true))
        assertEquals("stop listening", evaluateOfflineTokens("stop listening", listOf(0.55, 0.58), hasRealSpeech = true))
    }

    @Test fun exactTaskStopPhrasesCancelWithoutBlockingMultiWordInstructions() {
        for (phrase in listOf("stop", "Stop.", "cancel", "stop task", "cancel task!", "stop working", "abort", "중단", "멈춰")) {
            assertTrue(phrase, stopsRunningTask(phrase))
        }
        for (instruction in listOf("stop the music", "stop scrolling", "open bus stop", "stop listening", "cancel my alarm")) {
            assertFalse(instruction, stopsRunningTask(instruction))
        }
    }
}
