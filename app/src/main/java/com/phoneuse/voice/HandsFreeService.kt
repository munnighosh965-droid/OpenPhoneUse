package com.phoneuse.voice

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.app.VoiceTurns
import com.phoneuse.app.voiceLanguageNow
import com.phoneuse.assist.AssistSession
import com.phoneuse.assist.VoiceBridge
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale

class HandsFreeService : Service() {
    companion object {
        internal const val BUTTON = "com.phoneuse.action.ASSISTANT_BUTTON"
        private val buttonWake = AssistantWake()

        internal fun wakeFromButton() {
            buttonWake.request(SystemClock.elapsedRealtime())
            ListeningState.mute(false)
        }

        internal fun newConversation() {
            if (session.value != null) session.value = VoiceTurns.Session()
            wakeFromButton()
        }

        internal fun stopListening(context: android.content.Context) {
            enabled.value = false
            ListeningState.reset()
            context.rememberMic(false)
            context.stopService(Intent(context, HandsFreeService::class.java))
        }

        private const val CHANNEL = "hands_free"
        private const val MODEL = "vosk-model-small-en-us-0.15"
        private const val RATE = 16000
        private const val COMMAND_TIMEOUT_MS = 12_000L
        private const val FOLLOW_UP_SPEECH_MS = 10_000L
        private const val IDLE_STATUS = "Listening · say Jarvis"
        private const val TASK_STATUS = "Task running · speak to follow up"
        private const val FOLLOW_UP_STATUS = "Listening for directions · say Stop listening to end"

        private val enabled = MutableStateFlow(false)
        val active = enabled.asStateFlow()

        private val _capturing = MutableStateFlow(false)
        internal val capturingSpeech = _capturing.asStateFlow()

        @Volatile private var pendingFollowUpAt = 0L

        internal fun hasRecentPendingFollowUp(): Boolean =
            SystemClock.elapsedRealtime() - pendingFollowUpAt in 0L..1_500L

        // Each opt-in has its own identity. Disabling it invalidates even a task still finishing.
        private val session = MutableStateFlow<VoiceTurns.Session?>(null)
        internal val followUps = session.asStateFlow()

        internal fun keepListening(context: android.content.Context, on: Boolean) {
            context.micPrefs.edit().putBoolean("followUps", on).apply()
            session.value = if (on && active.value) VoiceTurns.Session() else null
        }

        private val microphone = Mutex()
        private val manual = mutableSetOf<VoiceRecognizer>()
        @Volatile private var dictating = false

        // VoiceRecognizer calls this on the main thread, including on cancellation.
        internal fun dictation(owner: VoiceRecognizer, busy: Boolean) {
            if (busy) manual.add(owner) else manual.remove(owner)
            dictating = manual.isNotEmpty()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val power by lazy { checkNotNull(getSystemService(PowerManager::class.java)) }
    private val lock by lazy { checkNotNull(getSystemService(KeyguardManager::class.java)) }
    private val audio by lazy { checkNotNull(getSystemService(AudioManager::class.java)) }
    private val notices by lazy { checkNotNull(getSystemService(NotificationManager::class.java)) }
    private var worker: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            rememberMic(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == BUTTON && unlocked() && (!AppGraph.runner.running.value || AppGraph.runner.allowMidTaskVoice())) {
            wakeFromButton()
        }
        if (worker != null) return START_NOT_STICKY
        try {
            HandsFreeSpeech.reset()
            notices.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis", NotificationManager.IMPORTANCE_LOW))
            check(allowed())
            status("Preparing offline speech…")
            session.value = if (micPrefs.getBoolean("followUps", DEFAULT_FOLLOW_UPS)) VoiceTurns.Session() else null
            enabled.value = true
            worker = scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        microphone.withLock {
                            Model(JarvisModels.directory(this@HandsFreeService, MODEL).path).use { model ->
                                Recognizer(model, RATE.toFloat(), WAKE_GRAMMAR).use { wake ->
                                    wake.setWords(true)
                                    wake.setEndpointerDelays(3f, 0.42f, 8f)
                                    KeywordCheck(JarvisModels.directory(this@HandsFreeService)).use { keyword ->
                                        listen(model, wake, keyword)
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failed()
                } catch (failure: LinkageError) {
                    failed()
                } finally {
                    stopSelf()
                }
            }
        } catch (failure: RuntimeException) {
            failed()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private var lastStatus: String? = null

    private fun status(message: String) {
        if (lastStatus == message) return
        val stop = PendingIntent.getService(
            this, 0, Intent(this, HandsFreeService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_widget_mic)
            .setContentTitle("Jarvis · hands-free mode")
            .setContentText(message)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build())
            .build()
        if (lastStatus == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(7315, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(7315, notification)
            }
        } else if (active.value && (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        ) {
            notices.notify(7315, notification)
        }
        lastStatus = message
    }

    private fun failed() {
        Toast.makeText(this, "Jarvis stopped. Check microphone, notifications and free storage.", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        HandsFreeSpeech.reset()
        buttonWake.clear()
        ListeningState.reset()
        enabled.value = false
        session.value = null
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun allowed() = PhoneUseAccessibilityService.connected.value &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        notices.areNotificationsEnabled() && notices.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun unlocked() = power.isInteractive && !lock.isKeyguardLocked && !lock.isDeviceLocked

    private fun runningVoiceTask() =
        AppGraph.runner.running.value && AppGraph.runner.allowMidTaskVoice()

    private fun ready() = enabled.value && !ListeningState.muted && !dictating &&
        VoiceBridge.activeSession.value == null && !AlarmVoiceState.active &&
        !com.phoneuse.app.ReadAloud.microphoneBlocked() &&
        (!AppGraph.runner.running.value || runningVoiceTask()) &&
        unlocked() && audio.mode == AudioManager.MODE_NORMAL

    private suspend fun listen(model: Model, wake: Recognizer, keyword: KeywordCheck) {
        var retries = 0
        var interrupted = false
        var promptedFollowUp = false
        while (currentCoroutineContext().isActive && enabled.value && allowed()) {
            if (!unlocked() || audio.mode != AudioManager.MODE_NORMAL) {
                buttonWake.clear()
                promptedFollowUp = false
                ListeningState.show(ListeningMode.HIDDEN)
                if (!interrupted) session.value?.let { session.compareAndSet(it, VoiceTurns.Session()) }
                interrupted = true
                status("Paused · unlock and say Jarvis again")
                delay(500)
                continue
            }
            interrupted = false
            if (!ready()) {
                buttonWake.clear()
                if (AppGraph.runner.running.value) promptedFollowUp = false
                val muted = ListeningState.muted && !AppGraph.runner.running.value
                val speaking = !muted && com.phoneuse.app.ReadAloud.speakingOrTailForOrb()
                val midTask = !muted && !speaking && runningVoiceTask()
                ListeningState.show(when {
                    muted -> ListeningMode.MUTED
                    speaking -> ListeningMode.SPEAKING
                    midTask -> ListeningMode.TASK
                    else -> ListeningMode.HIDDEN
                })
                status(when {
                    muted -> "Microphone muted · tap the ball to resume"
                    speaking -> "Speaking reply…"
                    midTask -> TASK_STATUS
                    else -> "Paused · listening resumes automatically"
                })
                delay(150)
                continue
            }
            try {
                val midTask = runningVoiceTask()
                val token = session.value
                val conversation = if (midTask) null else token?.let { AppGraph.runner.followUpConversation(it) }
                if (conversation == null) promptedFollowUp = false

                // Right after a task finishes, open one active Google/Android SpeechRecognizer follow-up window
                // before resting in low-power local standby.
                if (!midTask && conversation != null && !promptedFollowUp) {
                    promptedFollowUp = true
                    ListeningState.show(ListeningMode.FOLLOW_UP)
                    status(FOLLOW_UP_STATUS)
                    val dispatched = capturePlatformCommand(model, conversation, token, FOLLOW_UP_SPEECH_MS, ListeningMode.FOLLOW_UP, allowOfflineFallback = false)
                    if (dispatched) {
                        promptedFollowUp = false
                        retries = 0
                        continue
                    }
                    if (!ready() || !allowed() || session.value !== token) continue
                }

                val signal = if (buttonWake.consume(SystemClock.elapsedRealtime())) {
                    WakeSignal.WAKE
                } else {
                    awaitWakeOrStandby(model, wake, keyword, token, conversation, midTask)
                }
                when (signal) {
                    WakeSignal.WAKE -> {
                        if (!ready() || !allowed() || session.value !== token) continue
                        val currentMidTask = runningVoiceTask()
                        val mode = when {
                            currentMidTask -> ListeningMode.TASK
                            conversation != null -> ListeningMode.FOLLOW_UP
                            else -> ListeningMode.COMMAND
                        }
                        ListeningState.show(mode)
                        status(when {
                            currentMidTask -> TASK_STATUS
                            conversation != null -> FOLLOW_UP_STATUS
                            else -> "Listening for your command"
                        })
                        val dispatched = capturePlatformCommand(model, conversation, token, COMMAND_TIMEOUT_MS, mode, allowOfflineFallback = true)
                        if (dispatched) {
                            promptedFollowUp = false
                        } else if (!currentMidTask && conversation == null && !ListeningState.muted &&
                            !com.phoneuse.app.ReadAloud.speakingOrTailForOrb() && !runningVoiceTask()
                        ) {
                            ListeningState.show(ListeningMode.HIDDEN)
                            status(IDLE_STATUS)
                        }
                    }
                    is WakeSignal.Command -> {
                        if (dispatchCommand(conversation, token, signal.text)) {
                            promptedFollowUp = false
                        }
                    }
                    WakeSignal.None -> Unit
                }
                retries = 0
            } catch (busy: IllegalStateException) {
                if (++retries > 5) throw busy
                status("Microphone busy · retrying")
                delay(500L * retries)
            }
        }
    }

    private sealed interface WakeSignal {
        data object WAKE : WakeSignal
        data class Command(val text: String) : WakeSignal
        data object None : WakeSignal
    }

    private suspend fun awaitWakeOrStandby(
        model: Model,
        wake: Recognizer,
        keyword: KeywordCheck,
        token: VoiceTurns.Session?,
        conversation: Long?,
        midTask: Boolean,
    ): WakeSignal {
        val recorder = openRecorder() ?: return WakeSignal.None
        val effects = AudioEffects(recorder.audioSessionId)
        try {
            val decoder = if (conversation != null || midTask) {
                Recognizer(model, RATE.toFloat()).apply {
                    setWords(true)
                    setEndpointerDelays(5.0f, 0.75f, 15.0f)
                }
            } else {
                null
            }
            try {
                if (!ready() || !allowed() || session.value !== token) return WakeSignal.None
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                wake.reset()
                keyword.reset()
                var trigger = JarvisWake()
                val gate = SpeechEnergyGate()
                ListeningState.show(when {
                    midTask -> ListeningMode.TASK
                    conversation != null -> ListeningMode.FOLLOW_UP
                    else -> ListeningMode.HIDDEN
                })
                status(when {
                    midTask -> TASK_STATUS
                    conversation != null -> FOLLOW_UP_STATUS
                    else -> IDLE_STATUS
                })
                val buffer = ShortArray(RATE / 20)
                var frames = 0
                while (currentCoroutineContext().isActive && ready() && session.value === token && runningVoiceTask() == midTask) {
                    if (frames++ % 20 == 0 && !allowed()) return WakeSignal.None
                    val n = recorder.read(buffer, 0, buffer.size)
                    check(n > 0)
                    val now = SystemClock.elapsedRealtime()
                    if (buttonWake.consume(now)) return WakeSignal.WAKE

                    if (keyword.detected(buffer, n)) trigger.keyword(now)
                    if (wake.acceptWaveForm(buffer, n)) {
                        val result = JSONObject(wake.result)
                        val word = result.optJSONArray("result")?.optJSONObject(0)
                        val confirmed = trigger.confirm(
                            result.optString("text"),
                            word?.optDouble("conf") ?: 0.0,
                            (word?.optDouble("end") ?: 0.0) - (word?.optDouble("start") ?: 0.0),
                            now,
                        )
                        if (confirmed) return WakeSignal.WAKE
                    }

                    if (decoder != null) {
                        ListeningState.measure(buffer, n)
                        gate.observe(buffer, n)
                        if (decoder.acceptWaveForm(buffer, n)) {
                            val (text, confs) = parseVoskResult(decoder.result)
                            val hasSpeech = gate.hasRealSpeech()
                            gate.resetUtterance()
                            val command = evaluateOfflineTokens(text, confs, hasSpeech)
                            if (command != null) return WakeSignal.Command(command)
                        }
                    }
                }
                return WakeSignal.None
            } finally {
                decoder?.close()
            }
        } finally {
            effects.close()
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            }
            recorder.release()
            if (!ListeningState.muted && conversation == null && !midTask && !runningVoiceTask() &&
                !com.phoneuse.app.ReadAloud.speakingOrTailForOrb()
            ) {
                ListeningState.show(ListeningMode.HIDDEN)
            }
        }
    }

    private suspend fun capturePlatformCommand(
        model: Model,
        conversation: Long?,
        token: VoiceTurns.Session?,
        timeoutMs: Long,
        mode: ListeningMode,
        allowOfflineFallback: Boolean,
    ): Boolean {
        val languageTag = speechLanguageTag(AppGraph.voiceLanguageNow(), Locale.getDefault())
        _capturing.value = true
        val result = try {
            HandsFreeSpeech.capture(this, languageTag, timeoutMs) {
                ready() && allowed() && session.value === token &&
                    !buttonWake.hasPending(SystemClock.elapsedRealtime())
            }
        } finally {
            _capturing.value = false
        }
        when (result) {
            is SpeechCaptureResult.Command -> {
                if (AppGraph.runner.running.value) pendingFollowUpAt = SystemClock.elapsedRealtime()
                return dispatchCommand(conversation, token, result.text)
            }
            SpeechCaptureResult.NoSpeech -> return false
            is SpeechCaptureResult.Fallback -> {
                if (!allowOfflineFallback || !ready() || !allowed() || session.value !== token) return false
                val offline = captureOfflineCommand(model, token, mode) ?: return false
                if (AppGraph.runner.running.value) pendingFollowUpAt = SystemClock.elapsedRealtime()
                return dispatchCommand(conversation, token, offline)
            }
        }
    }

    private suspend fun captureOfflineCommand(
        model: Model,
        token: VoiceTurns.Session?,
        mode: ListeningMode,
    ): String? {
        val recorder = openRecorder() ?: return null
        val effects = AudioEffects(recorder.audioSessionId)
        try {
            Recognizer(model, RATE.toFloat()).use { decoder ->
                decoder.setWords(true)
                decoder.setEndpointerDelays(5.0f, 0.75f, 12.0f)
                if (!ready() || !allowed() || session.value !== token) return null
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                ListeningState.show(mode)
                val gate = SpeechEnergyGate()
                val window = CommandWindow(false).apply { afterReply(SystemClock.elapsedRealtime()) }
                val buffer = ShortArray(RATE / 20)
                var frames = 0
                while (currentCoroutineContext().isActive && ready() && session.value === token) {
                    val now = SystemClock.elapsedRealtime()
                    if (!window.listening(now) || buttonWake.hasPending(now)) break
                    if (frames++ % 20 == 0 && !allowed()) return null
                    val n = recorder.read(buffer, 0, buffer.size)
                    check(n > 0)
                    ListeningState.measure(buffer, n)
                    gate.observe(buffer, n)
                    if (!decoder.acceptWaveForm(buffer, n)) continue
                    val (text, confs) = parseVoskResult(decoder.result)
                    val hasSpeech = gate.hasRealSpeech()
                    gate.resetUtterance()
                    val cmd = evaluateOfflineTokens(text, confs, hasSpeech)
                    if (cmd != null) return cmd
                }
                if (ready() && allowed() && session.value === token && gate.hasRealSpeech()) {
                    val (text, confs) = parseVoskResult(decoder.finalResult)
                    return evaluateOfflineTokens(text, confs, hasRealSpeech = true)
                }
                return null
            }
        } finally {
            effects.close()
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            }
            recorder.release()
        }
    }

    private suspend fun dispatchCommand(conversation: Long?, token: VoiceTurns.Session?, command: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!allowed() || session.value !== token) return@withContext false
            if (ListeningState.muted || dictating || VoiceBridge.activeSession.value != null || AlarmVoiceState.active ||
                !unlocked() || audio.mode != AudioManager.MODE_NORMAL
            ) {
                return@withContext false
            }
            if (stopsListening(command)) {
                stopListening(this@HandsFreeService)
                return@withContext true
            }
            if (AppGraph.runner.running.value) {
                if (stopsRunningTask(command)) {
                    pendingFollowUpAt = 0L
                    AppGraph.runner.stop()
                    return@withContext true
                }
                if (!AppGraph.runner.allowMidTaskVoice()) {
                    pendingFollowUpAt = 0L
                    return@withContext false
                }
                if (AppGraph.runner.steerOrAnswerOverlay(command)) {
                    pendingFollowUpAt = 0L
                    return@withContext true
                }
                withTimeoutOrNull(2_500L) { AppGraph.runner.running.first { !it } }
                val targetConversation = token?.let { AppGraph.runner.followUpConversation(it) }
                    ?: AppGraph.runner.activeConversation.value
                pendingFollowUpAt = 0L
                ListeningState.show(ListeningMode.TASK)
                if (!AppGraph.runner.send(targetConversation, command, Source.ASSIST, voiceSession = token)) {
                    ListeningState.show(ListeningMode.HIDDEN)
                    return@withContext false
                }
                return@withContext true
            }
            if (conversation != token?.let { AppGraph.runner.followUpConversation(it) }) return@withContext false
            ListeningState.show(ListeningMode.TASK)
            if (AssistSession.currentBlocker() == null) {
                if (!AppGraph.runner.send(conversation, command, Source.ASSIST, voiceSession = token)) {
                    ListeningState.show(ListeningMode.HIDDEN)
                    return@withContext false
                }
                return@withContext true
            }
            ListeningState.show(ListeningMode.HIDDEN)
            false
        }

    private fun openRecorder(): AudioRecord? {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, encoding)
        check(minimum > 0)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        return AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, channel, encoding, maxOf(minimum, RATE))
    }

    private fun parseVoskResult(rawJson: String): Pair<String, List<Double>> {
        val obj = JSONObject(rawJson)
        val text = obj.optString("text")
        val arr = obj.optJSONArray("result")
        val confs = if (arr != null) {
            List(arr.length()) { idx -> arr.optJSONObject(idx)?.optDouble("conf", 1.0) ?: 1.0 }
        } else {
            emptyList()
        }
        return text to confs
    }

    private class AudioEffects(sessionId: Int) : AutoCloseable {
        private val suppressor = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        private val canceler = if (AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        private val gain = if (AutomaticGainControl.isAvailable()) {
            runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else null

        override fun close() {
            runCatching { suppressor?.release() }
            runCatching { canceler?.release() }
            runCatching { gain?.release() }
        }
    }
}
