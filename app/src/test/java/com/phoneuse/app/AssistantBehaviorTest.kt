package com.phoneuse.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantBehaviorTest {
    @Test
    fun assistantAndDeviceOverlayRunsAlwaysSpeakReplyWhenFinished() {
        assertTrue(shouldSpeakReply(Source.ASSIST, deviceUsed = false, overlayUsed = false, cancelled = false, hasAnswer = true, readAloudSetting = false))
        assertTrue(shouldSpeakReply(Source.ASSIST, deviceUsed = true, overlayUsed = true, cancelled = false, hasAnswer = true, readAloudSetting = false))
        assertTrue(shouldSpeakReply(Source.APP, deviceUsed = true, overlayUsed = true, cancelled = false, hasAnswer = true, readAloudSetting = false))
        assertTrue(shouldSpeakReply(Source.CARD, deviceUsed = false, overlayUsed = true, cancelled = false, hasAnswer = true, readAloudSetting = false))
    }

    @Test
    fun inAppChatFollowsReadAloudSettingAndRoutinesNeverAutoSpeak() {
        assertFalse(shouldSpeakReply(Source.APP, deviceUsed = false, overlayUsed = false, cancelled = false, hasAnswer = true, readAloudSetting = false))
        assertTrue(shouldSpeakReply(Source.APP, deviceUsed = false, overlayUsed = false, cancelled = false, hasAnswer = true, readAloudSetting = true))
        assertFalse(shouldSpeakReply(Source.ROUTINE, deviceUsed = true, overlayUsed = true, cancelled = false, hasAnswer = true, readAloudSetting = true))
        assertFalse(shouldSpeakReply(Source.ASSIST, deviceUsed = true, overlayUsed = true, cancelled = true, hasAnswer = true, readAloudSetting = true))
        assertFalse(shouldSpeakReply(Source.ASSIST, deviceUsed = true, overlayUsed = true, cancelled = false, hasAnswer = false, readAloudSetting = true))
    }

    @Test
    fun midTaskVoiceSteeringAllowedForAssistantAndOverlayTasksOnly() {
        assertFalse(shouldAllowMidTaskVoice(running = false, source = Source.ASSIST, overlayActive = true))
        assertTrue(shouldAllowMidTaskVoice(running = true, source = Source.ASSIST, overlayActive = false))
        assertTrue(shouldAllowMidTaskVoice(running = true, source = Source.APP, overlayActive = true))
        assertTrue(shouldAllowMidTaskVoice(running = true, source = Source.CARD, overlayActive = true))
        assertFalse(shouldAllowMidTaskVoice(running = true, source = Source.APP, overlayActive = false))
        assertFalse(shouldAllowMidTaskVoice(running = true, source = Source.ROUTINE, overlayActive = true))
    }
}
