package com.phoneuse.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.zip.ZipInputStream

internal object JarvisModels {
    private val install = Mutex()

    // Both JNI engines require ordinary paths. Install atomically, off the main thread.
    suspend fun directory(context: Context, archive: String = "jarvis-v1"): File = install.withLock {
        val target = File(context.noBackupFilesDir, archive)
        if (target.isDirectory) return@withLock target
        val temp = File(context.noBackupFilesDir, "$archive.partial")
        temp.deleteRecursively()
        ZipInputStream(context.assets.open("$archive.zip")).use { zip ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val file = File(temp, entry.name.removePrefix("$archive/"))
                check(file.canonicalPath.startsWith(temp.canonicalPath + File.separator))
                file.parentFile?.mkdirs()
                file.outputStream().use { zip.copyTo(it) }
            }
        }
        check(temp.renameTo(target))
        target
    }
}

/** Independent acoustic check for the single wake word. Each new capture gets a fresh stream. */
internal class KeywordCheck(root: File) : AutoCloseable {
    private val dir = File(root, "wake")
    private val engine = KeywordSpotter(null, KeywordSpotterConfig().apply {
        modelConfig.transducer.encoder = "$dir/encoder.onnx"
        modelConfig.transducer.decoder = "$dir/decoder.onnx"
        modelConfig.transducer.joiner = "$dir/joiner.onnx"
        modelConfig.tokens = "$dir/tokens.txt"
        modelConfig.numThreads = 1
        keywordsFile = "$dir/jarvis.txt"
        keywordsThreshold = 0.05f
        keywordsScore = 3f
        numTrailingBlanks = 2
    })
    private var stream: OnlineStream? = null
    private var samples = FloatArray(800)

    fun reset() {
        stream?.release()
        stream = null
    }

    fun detected(buffer: ShortArray, n: Int): Boolean {
        val current = stream ?: engine.createStream("").also { stream = it }
        if (samples.size != n) samples = FloatArray(n)
        for (i in 0 until n) samples[i] = buffer[i] / 32768f
        current.acceptWaveform(samples, 16000)
        while (engine.isReady(current)) {
            engine.decode(current)
            if (engine.getResult(current).keyword == "JARVIS") {
                engine.reset(current)
                return true
            }
        }
        return false
    }

    override fun close() {
        reset()
        engine.release()
    }
}
