package com.phoneuse.app

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * English replies use the packaged UK voice. Other languages use Android text-to-speech.
 * The engine starts on first use; text asked for before it is ready is spoken once it is.
 */
object ReadAloud {
    private const val TAG = "ReadAloud"
    private const val UTTERANCE = "phoneuse-reply"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var playback: Job? = null
    @Volatile private var quietUntil = 0L

    fun microphoneBlocked() = speaking.value || android.os.SystemClock.elapsedRealtime() < quietUntil

    fun prepareEnglish(context: Context) {
        scope.launch {
            try {
                BritishSpeech.prepare(context.applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "Could not preload UK speech", e)
            } catch (e: LinkageError) {
                Log.w(TAG, "UK speech library unavailable", e)
            }
        }
    }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: Pair<String, Locale>? = null

    /** Each reading's chunks share a number; only the last chunk's end clears [speaking]. */
    private var reading = 0

    @Volatile
    private var lastChunk: String? = null

    private val _speaking = MutableStateFlow(false)

    /** True while a reply is being read; the chat's menu offers "읽기 멈추기" then. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** Reads [text] (Markdown marks dropped) in [language] (a BCP-47 tag; null = the device language). */
    @Synchronized
    fun speak(context: Context, text: String, language: String? = null) {
        val plain = plain(text)
        if (plain.isBlank()) return
        val locale = language?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        stop()
        _speaking.value = true
        if (locale.language == "en" && plain.none { it.isLetter() && it.code > 0x024F }) {
            val id = ++reading
            val app = context.applicationContext
            playback = scope.launch {
                try {
                    BritishSpeech.speak(app, plain)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w(TAG, "UK speech failed", e)
                } catch (e: LinkageError) {
                    Log.w(TAG, "UK speech unavailable", e)
                } finally {
                    synchronized(this@ReadAloud) { if (id == reading) finished() }
                }
            }
            return
        }
        val engine = tts
        if (engine == null) {
            pending = plain to locale
            tts = TextToSpeech(context.applicationContext) { status -> onInit(status) }
            return
        }
        if (!ready) {
            pending = plain to locale
            return
        }
        say(engine, plain, locale)
    }

    @Synchronized
    fun stop() {
        reading++
        playback?.cancel()
        playback = null
        pending = null
        lastChunk = null
        tts?.stop()
        if (speaking.value) finished()
    }

    private fun finished() {
        // Block the speaker tail as well as playback so it cannot become a follow-up.
        quietUntil = android.os.SystemClock.elapsedRealtime() + 600
        _speaking.value = false
    }

    @Synchronized
    private fun ended(id: String?) {
        if (id != null && id == lastChunk) {
            lastChunk = null
            finished()
        }
    }

    @Synchronized
    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "text-to-speech unavailable ($status)")
            engine.shutdown()
            tts = null
            if (pending != null) finished()
            pending = null
            return
        }
        ready = true
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                ended(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                ended(utteranceId)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                ended(utteranceId)
            }
        })
        pending?.let { (text, locale) -> say(engine, text, locale) }
        pending = null
    }

    private fun say(engine: TextToSpeech, text: String, locale: Locale) {
        if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) engine.language = locale
        // Long answers go in pieces the engine accepts; the first flushes whatever was being read.
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        val parts = text.chunked(max)
        val id = ++reading
        lastChunk = "$UTTERANCE-$id-${parts.lastIndex}"
        parts.forEachIndexed { i, part ->
            if (engine.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    null, "$UTTERANCE-$id-$i") != TextToSpeech.SUCCESS) {
                stop()
                return
            }
        }
    }

    /** The reply as it should sound: no Markdown marks, links read by their text. */
    fun plain(markdown: String): String =
        markdown
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""!?\[([^\]]*)]\((?:[^()]|\([^()]*\))*\)"""), "$1")
            .replace(Regex("""(?m)^\s{0,3}(#{1,6}\s+|>\s?|[-*+]\s+|\d+\.\s+)"""), "")
            .replace(Regex("""[*_`~|]"""), "")
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
}
