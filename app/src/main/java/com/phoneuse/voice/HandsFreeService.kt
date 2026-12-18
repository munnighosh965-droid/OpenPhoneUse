package com.phoneuse.voice

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MediaPlayer
import android.os.SystemClock
import android.os.PowerManager
import android.widget.Toast
import com.phoneuse.R
import com.phoneuse.app.VoiceTurns
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.assist.AssistSession
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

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
        private val enabled = MutableStateFlow(false)
        val active = enabled.asStateFlow()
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
        if (intent?.action == BUTTON && unlocked() && !AppGraph.runner.running.value) wakeFromButton()
        if (worker != null) return START_NOT_STICKY
        try {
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
                                val reply = checkNotNull(MediaPlayer.create(this@HandsFreeService, R.raw.yes_sir))
                                try {
                                    Recognizer(model, RATE.toFloat(), WAKE_GRAMMAR).use { wake ->
                                        wake.setWords(true)
                                        wake.setEndpointerDelays(3f, 0.42f, 8f)
                                        KeywordCheck(JarvisModels.directory(this@HandsFreeService)).use { keyword ->
                                            listen(model, wake, reply, keyword)
                                        }
                                    }
                                } finally {
                                    reply.release()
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
        val stop = PendingIntent.getService(this, 0, Intent(this, HandsFreeService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_widget_mic)
            .setContentTitle("Jarvis · hands-free mode")
            .setContentText(message)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build())
            .build()
        if (lastStatus == null) {
            startForeground(7315, notification)
        } else if (active.value && (android.os.Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
            notices.notify(7315, notification)
        }
        lastStatus = message
    }

    private fun failed() {
        Toast.makeText(this, "Jarvis stopped. Check microphone, notifications and free storage.", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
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

    private fun ready() = enabled.value && !ListeningState.muted && !dictating && !com.phoneuse.app.ReadAloud.microphoneBlocked() && !AppGraph.runner.running.value &&
        unlocked() && audio.mode == AudioManager.MODE_NORMAL

    private suspend fun listen(model: Model, wake: Recognizer, reply: MediaPlayer, keyword: KeywordCheck) {
        var retries = 0
        var interrupted = false
        while (currentCoroutineContext().isActive && enabled.value && allowed()) {
            if (!unlocked() || audio.mode != AudioManager.MODE_NORMAL) {
                buttonWake.clear()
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
                val muted = ListeningState.muted && !AppGraph.runner.running.value
                ListeningState.show(if (muted) ListeningMode.MUTED else ListeningMode.HIDDEN)
                status(if (muted) "Microphone muted · tap the mic to resume" else "Paused · listening resumes automatically")
                delay(150)
                continue
            }
            try {
                capture(model, wake, reply, keyword)
                retries = 0
            } catch (busy: IllegalStateException) {
                if (++retries > 5) throw busy
                status("Microphone busy · retrying")
                delay(500L * retries)
            }
        }
    }

    private suspend fun capture(model: Model, wake: Recognizer, reply: MediaPlayer, keyword: KeywordCheck) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, encoding)
        check(minimum > 0)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, channel, encoding, maxOf(minimum, RATE))
        try {
            Recognizer(model, RATE.toFloat()).use { decoder ->
                if (!ready() || !allowed()) return
                val token = session.value
                val conversation = token?.let { AppGraph.runner.followUpConversation(it) }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                wake.reset()
                keyword.reset()
                var trigger = JarvisWake()
                val window = CommandWindow(conversation != null)
                val idle = "Listening · say Jarvis"
                val direct = "Listening for directions · say Stop listening to end"
                ListeningState.show(if (conversation == null) ListeningMode.HIDDEN else ListeningMode.FOLLOW_UP)
                status(if (conversation == null) idle else direct)
                val buffer = ShortArray(RATE / 20)
                var frames = 0
                var accepting = conversation != null
                while (currentCoroutineContext().isActive && ready() && session.value === token) {
                    if (frames++ % 20 == 0 && !allowed()) return
                    val n = recorder.read(buffer, 0, buffer.size)
                    check(n > 0)
                    val now = SystemClock.elapsedRealtime()
                    val button = buttonWake.consume(now)
                    var confirmed = false
                    if (!button && !window.listening(now)) {
                        if (keyword.detected(buffer, n)) trigger.keyword(now)
                        if (wake.acceptWaveForm(buffer, n)) {
                            val result = JSONObject(wake.result)
                            val word = result.optJSONArray("result")?.optJSONObject(0)
                            confirmed = trigger.confirm(result.optString("text"), word?.optDouble("conf") ?: 0.0,
                                (word?.optDouble("end") ?: 0.0) - (word?.optDouble("start") ?: 0.0), now)
                        }
                    }
                    if (button || confirmed) {
                        // Close capture during playback. The speaker must never become the next instruction.
                        recorder.stop()
                        if (!ready() || !allowed() || session.value !== token) return
                        ListeningState.show(ListeningMode.REPLY)
                        reply.start()
                        status("Yes, sir · listening after the reply")
                        try {
                            while (reply.isPlaying) delay(15)
                        } finally {
                            if (reply.isPlaying) {
                                reply.pause()
                                reply.seekTo(0)
                            }
                        }
                        if (!ready() || !allowed() || session.value !== token) return
                        decoder.reset()
                        wake.reset()
                        keyword.reset()
                        trigger = JarvisWake()
                        recorder.startRecording()
                        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        window.afterReply(SystemClock.elapsedRealtime())
                        accepting = true
                        ListeningState.show(if (conversation == null) ListeningMode.COMMAND else ListeningMode.FOLLOW_UP)
                        status(if (conversation == null) "Listening for your command" else direct)
                        continue
                    }
                    if (!window.listening(now)) {
                        if (accepting) {
                            decoder.reset()
                            ListeningState.show(ListeningMode.HIDDEN)
                            status(idle)
                            accepting = false
                        }
                        continue
                    }
                    ListeningState.measure(buffer, n)
                    if (!decoder.acceptWaveForm(buffer, n)) continue
                    val command = window.command(JSONObject(decoder.result).optString("text"), now) ?: continue
                    ListeningState.show(ListeningMode.HIDDEN)
                    recorder.stop()
                    withContext(Dispatchers.Main.immediate) {
                        if (!ready() || !allowed() || session.value !== token) return@withContext
                        if (stopsListening(command)) {
                            rememberMic(false)
                            stopSelf()
                            return@withContext
                        }
                        if (conversation != token?.let { AppGraph.runner.followUpConversation(it) }) return@withContext
                        if (AssistSession.currentBlocker() == null) {
                            AppGraph.runner.send(conversation, command, Source.ASSIST, voiceSession = token)
                        }
                    }
                    return
                }
            }
        } finally {
            if (!ListeningState.muted) ListeningState.show(ListeningMode.HIDDEN)
            recorder.release()
        }
    }

}
