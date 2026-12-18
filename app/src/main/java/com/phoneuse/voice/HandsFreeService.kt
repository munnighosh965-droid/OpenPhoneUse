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
import java.io.File
import java.util.zip.ZipInputStream

class HandsFreeService : Service() {
    companion object {
        internal const val BUTTON = "com.phoneuse.action.ASSISTANT_BUTTON"
        private val buttonWake = AssistantWake()
        internal fun wakeFromButton() = buttonWake.request(SystemClock.elapsedRealtime())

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
                            Model(modelPath()).use { model ->
                                val reply = checkNotNull(MediaPlayer.create(this@HandsFreeService, R.raw.yes_sir))
                                try {
                                    Recognizer(model, RATE.toFloat(), WAKE_GRAMMAR).use { wake ->
                                        listen(model, wake, reply)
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

    private fun ready() = !dictating && !com.phoneuse.app.ReadAloud.speaking.value && !AppGraph.runner.running.value &&
        unlocked() && audio.mode == AudioManager.MODE_NORMAL

    private suspend fun listen(model: Model, wake: Recognizer, reply: MediaPlayer) {
        var retries = 0
        var interrupted = false
        while (currentCoroutineContext().isActive && allowed()) {
            if (!unlocked() || audio.mode != AudioManager.MODE_NORMAL) {
                buttonWake.clear()
                if (!interrupted) session.value?.let { session.compareAndSet(it, VoiceTurns.Session()) }
                interrupted = true
                status("Paused · unlock and say Jarvis again")
                delay(500)
                continue
            }
            interrupted = false
            if (!ready()) {
                buttonWake.clear()
                status("Paused · listening resumes automatically")
                delay(150)
                continue
            }
            try {
                capture(model, wake, reply)
                retries = 0
            } catch (busy: IllegalStateException) {
                if (++retries > 5) throw busy
                status("Microphone busy · retrying")
                delay(500L * retries)
            }
        }
    }

    private suspend fun capture(model: Model, wake: Recognizer, reply: MediaPlayer) {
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
                val trigger = JarvisWake()
                val window = CommandWindow(conversation != null)
                val idle = "Listening · say Jarvis"
                val direct = "Listening for directions · say Stop listening to end"
                status(if (conversation == null) idle else direct)
                val buffer = ShortArray(RATE / 20)
                var frames = 0
                var accepting = conversation != null
                while (currentCoroutineContext().isActive && ready() && session.value === token) {
                    if (frames++ % 20 == 0 && !allowed()) return
                    val n = recorder.read(buffer, 0, buffer.size)
                    check(n > 0)
                    val end = wake.acceptWaveForm(buffer, n)
                    val heard = if (end) JSONObject(wake.result).optString("text")
                        else JSONObject(wake.partialResult).optString("partial")
                    if (buttonWake.consume(SystemClock.elapsedRealtime()) || trigger.detected(heard, end)) {
                        // Close capture during playback. The speaker must never become the next instruction.
                        recorder.stop()
                        if (!ready() || !allowed() || session.value !== token) return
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
                        recorder.startRecording()
                        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        window.afterReply(SystemClock.elapsedRealtime())
                        accepting = true
                        status(if (conversation == null) "Listening for your command" else direct)
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (!window.listening(now)) {
                        if (accepting) {
                            decoder.reset()
                            status(idle)
                            accepting = false
                        }
                        continue
                    }
                    if (!decoder.acceptWaveForm(buffer, n)) continue
                    val command = window.command(JSONObject(decoder.result).optString("text"), now) ?: continue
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
            recorder.release()
        }
    }

    // Install atomically so a stopped first launch can safely be retried.
    private suspend fun modelPath(): String {
        val target = File(noBackupFilesDir, MODEL)
        if (target.isDirectory) return target.path
        val temp = File(noBackupFilesDir, "$MODEL.partial")
        temp.deleteRecursively()
        ZipInputStream(assets.open("$MODEL.zip")).use { zip ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val file = File(temp, entry.name.removePrefix("$MODEL/"))
                check(file.canonicalPath.startsWith(temp.canonicalPath + File.separator))
                file.parentFile?.mkdirs()
                file.outputStream().use { zip.copyTo(it) }
            }
        }
        check(temp.renameTo(target))
        return target.path
    }
}
