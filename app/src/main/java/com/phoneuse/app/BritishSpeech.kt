package com.phoneuse.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.phoneuse.voice.JarvisModels
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.File

/** The same offline UK male voice as the pre-rendered wake response. All synthesis runs off main. */
internal object BritishSpeech {
    private val lock = Mutex()
    private var cached: OfflineTts? = null

    private suspend fun engine(context: Context): OfflineTts {
        cached?.let { return it }
        val dir = File(JarvisModels.directory(context), "voice")
        return OfflineTts(null, OfflineTtsConfig().apply {
            model.numThreads = 2
            model.vits.model = "$dir/voice.onnx"
            model.vits.tokens = "$dir/tokens.txt"
            model.vits.dataDir = "$dir/espeak-ng-data"
        }).also { cached = it }
    }

    suspend fun prepare(context: Context) = lock.withLock { engine(context); Unit }

    suspend fun speak(context: Context, text: String) = lock.withLock {
        val engine = engine(context)
        for (part in speechParts(text)) {
            currentCoroutineContext().ensureActive()
            val audio = engine.generate(part, 0, 1f)
            currentCoroutineContext().ensureActive()
            if (audio.samples.isNotEmpty()) play(audio.samples, audio.sampleRate)
        }
    }

    private suspend fun play(samples: FloatArray, rate: Int) {
        val bufferBytes = maxOf(rate, AudioTrack.getMinBufferSize(rate,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT))
        // A streaming track may wait for a full buffer before playing short replies like “Done”.
        val pcm = if (samples.size < bufferBytes / 4) samples.copyOf(bufferBytes / 4) else samples
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            track.play()
            withTimeout(5000L + samples.size * 1000L / rate) {
                var offset = 0
                while (offset < pcm.size) {
                    currentCoroutineContext().ensureActive()
                    val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0)
                    if (n == 0) delay(15) else offset += n
                }
                while (track.playbackHeadPosition < samples.size) delay(15)
            }
        } finally {
            track.release()
        }
    }
}

/** Limit native synthesis memory and stop latency even for replies with no punctuation. */
internal fun speechParts(text: String): Sequence<String> = sequence {
    var start = 0
    while (start < text.length) {
        var end = minOf(text.length, start + 180)
        if (end < text.length) {
            val split = text.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), end - 1)
            val space = text.lastIndexOf(' ', end - 1)
            if (split >= start + 40) end = split + 1
            else if (space > start) end = space + 1
            else if (text[end - 1].isHighSurrogate()) end--
        }
        val part = text.substring(start, end).trim()
        if (part.any(Char::isLetterOrDigit)) yield(part)
        start = end
    }
}
