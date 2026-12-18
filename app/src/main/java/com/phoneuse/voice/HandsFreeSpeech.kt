package com.phoneuse.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.MainThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal sealed interface SpeechCaptureResult {
    data class Command(val text: String) : SpeechCaptureResult
    data object NoSpeech : SpeechCaptureResult
    data class Fallback(val reason: String) : SpeechCaptureResult
}

/**
 * Headless platform SpeechRecognizer runner for Jarvis hands-free commands. Uses the device's
 * Google/Android recognition service (or Android's on-device recognizer on API 31+) and signals
 * [SpeechCaptureResult.Fallback] when offline or restricted so [HandsFreeService] can drop straight
 * into enhanced local recognition.
 */
internal object HandsFreeSpeech {
    private const val FINAL_WAIT_MS = 3_500L
    private const val MAX_SPEECH_MS = 20_000L
    private const val SERVICE_COOLDOWN_MS = 60_000L
    private const val POLL_INTERVAL_MS = 80L

    private val NETWORK_ERRORS = setOf(
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
    )
    private val SERVICE_BLOCKED_ERRORS = setOf(
        SpeechRecognizer.ERROR_AUDIO,
        SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
    )

    private val serviceCooldownUntil = AtomicLong(0L)

    fun reset() {
        serviceCooldownUntil.set(0L)
    }

    suspend fun capture(
        context: Context,
        languageTag: String,
        timeoutMs: Long,
        isStillValid: () -> Boolean,
    ): SpeechCaptureResult = withContext(Dispatchers.Main.immediate) {
        val primary = VoiceRecognizer.detectEngine(context)
        if (primary == VoiceEngine.Dialog) return@withContext SpeechCaptureResult.Fallback("dialog_only")

        val now = SystemClock.elapsedRealtime()
        val onDeviceAvailable = VoiceRecognizer.isOnDeviceAvailable(context)
        val firstEngine = if (primary is VoiceEngine.Service && now < serviceCooldownUntil.get()) {
            if (onDeviceAvailable) VoiceEngine.OnDevice else return@withContext SpeechCaptureResult.Fallback("service_cooldown")
        } else {
            primary
        }

        val first = runEngine(context, firstEngine, languageTag, timeoutMs, isStillValid)
        if (first is Attempt.Done) return@withContext first.result
        val err = (first as Attempt.Error).code

        if (err == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
            if (!isStillValid()) return@withContext SpeechCaptureResult.NoSpeech
            val retry = runEngine(context, firstEngine, languageTag, timeoutMs, isStillValid)
            if (retry is Attempt.Done) return@withContext retry.result
        }

        if (firstEngine is VoiceEngine.Service && err in SERVICE_BLOCKED_ERRORS) {
            serviceCooldownUntil.set(SystemClock.elapsedRealtime() + SERVICE_COOLDOWN_MS)
        }

        if (firstEngine is VoiceEngine.Service && onDeviceAvailable &&
            (err in NETWORK_ERRORS || err in SERVICE_BLOCKED_ERRORS ||
                err == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || err == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        ) {
            if (!isStillValid()) return@withContext SpeechCaptureResult.NoSpeech
            val onDevice = runEngine(context, VoiceEngine.OnDevice, languageTag, timeoutMs, isStillValid)
            if (onDevice is Attempt.Done) return@withContext onDevice.result
        }

        SpeechCaptureResult.Fallback("error_$err")
    }

    private sealed interface Attempt {
        data class Done(val result: SpeechCaptureResult) : Attempt
        data class Error(val code: Int) : Attempt
    }

    @MainThread
    private suspend fun runEngine(
        context: Context,
        engine: VoiceEngine,
        languageTag: String,
        timeoutMs: Long,
        isStillValid: () -> Boolean,
    ): Attempt {
        val recognizer = createRecognizer(context, engine) ?: return Attempt.Error(SpeechRecognizer.ERROR_CLIENT)
        val handler = Handler(Looper.getMainLooper())
        val outcome = CompletableDeferred<Attempt>()
        var heardSpeech = false
        var speechStartedAt = 0L
        var latestPartial: String? = null
        var stoppedForTimeout = false

        fun finishFromPartial() {
            val cmd = latestPartial?.let { pickVoiceCommand(listOf(it), null) }
            outcome.complete(Attempt.Done(if (cmd != null) SpeechCaptureResult.Command(cmd) else SpeechCaptureResult.NoSpeech))
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() {
                if (!heardSpeech) {
                    heardSpeech = true
                    speechStartedAt = SystemClock.elapsedRealtime()
                }
            }

            override fun onRmsChanged(rmsdB: Float) {
                ListeningState.measureRms(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ finishFromPartial() }, FINAL_WAIT_MS)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }
                if (text != null) {
                    if (!heardSpeech) {
                        heardSpeech = true
                        speechStartedAt = SystemClock.elapsedRealtime()
                    }
                    latestPartial = text
                }
            }

            override fun onResults(results: Bundle?) {
                handler.removeCallbacksAndMessages(null)
                val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val scores = results?.getFloatArray(RecognizerIntent.EXTRA_CONFIDENCE_SCORES)
                val cmd = pickVoiceCommand(texts, scores)
                outcome.complete(
                    Attempt.Done(if (cmd != null) SpeechCaptureResult.Command(cmd) else SpeechCaptureResult.NoSpeech),
                )
            }

            override fun onError(error: Int) {
                handler.removeCallbacksAndMessages(null)
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    finishFromPartial()
                    return
                }
                val cmd = if (heardSpeech) latestPartial?.let { pickVoiceCommand(listOf(it), null) } else null
                if (cmd != null) {
                    outcome.complete(Attempt.Done(SpeechCaptureResult.Command(cmd)))
                } else {
                    outcome.complete(Attempt.Error(error))
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, true)
        }

        return try {
            try {
                recognizer.startListening(intent)
            } catch (_: RuntimeException) {
                return Attempt.Error(SpeechRecognizer.ERROR_CLIENT)
            }
            val startMs = SystemClock.elapsedRealtime()
            val silentDeadline = startMs + timeoutMs
            while (!outcome.isCompleted) {
                if (!isStillValid()) {
                    return Attempt.Done(SpeechCaptureResult.NoSpeech)
                }
                val now = SystemClock.elapsedRealtime()
                val limit = if (heardSpeech) maxOf(silentDeadline, speechStartedAt + MAX_SPEECH_MS) else silentDeadline
                if (now >= limit) {
                    if (heardSpeech && !stoppedForTimeout) {
                        stoppedForTimeout = true
                        runCatching { recognizer.stopListening() }
                        handler.postDelayed({ finishFromPartial() }, 1_500L)
                    } else if (!heardSpeech) {
                        return Attempt.Done(SpeechCaptureResult.NoSpeech)
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
            outcome.await()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                handler.removeCallbacksAndMessages(null)
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
            }
        }
    }

    @MainThread
    private fun createRecognizer(context: Context, engine: VoiceEngine): SpeechRecognizer? = runCatching {
        when (engine) {
            is VoiceEngine.Service -> SpeechRecognizer.createSpeechRecognizer(
                context,
                ComponentName(engine.packageName, engine.className),
            )
            VoiceEngine.OnDevice -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                null
            }
            VoiceEngine.Dialog -> null
        }
    }.getOrNull()
}
