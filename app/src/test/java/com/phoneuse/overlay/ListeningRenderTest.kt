package com.phoneuse.overlay

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import com.phoneuse.voice.ListeningMode
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListeningRenderTest {
    @Test fun controlsRenderAndDispatchTheFiveActions() {
        val taps = mutableListOf<VoiceButton>()
        var minimized = false
        val bar = ListeningBar(RuntimeEnvironment.getApplication(), ListeningMode.COMMAND,
            { taps.add(it) }, { minimized = true })
        val exact = View.MeasureSpec.EXACTLY
        bar.measure(View.MeasureSpec.makeMeasureSpec(538, exact), View.MeasureSpec.makeMeasureSpec(104, exact))
        bar.layout(0, 0, 538, 104)
        assertEquals(5, bar.childCount)
        val bitmap = Bitmap.createBitmap(576, 304, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(38, 39, 45))
        canvas.save()
        canvas.translate(19f, 26f)
        bar.draw(canvas)
        canvas.restore()
        val art = ListeningArt()
        for (i in 0 until 4) {
            canvas.save()
            canvas.translate(27f + 139f * i, 171f)
            art.orb(canvas, 104f, 104f, i * 1.3f, i / 3f, false)
            canvas.restore()
        }
        val file = File("build/reports/listening-controls/voice.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(Color.blue(bitmap.getPixel(288, 121)) > 120)
        assertTrue(Color.blue(bitmap.getPixel(288, 40)) < 55)
        assertTrue(Color.red(bitmap.getPixel(496, 252)) > Color.red(bitmap.getPixel(79, 252)))
        for (i in 0 until 5) {
            assertFalse(bar.getChildAt(i).contentDescription.isNullOrEmpty())
            bar.getChildAt(i).performClick()
        }
        assertTrue(minimized)
        assertEquals(listOf(VoiceButton.NEW, VoiceButton.OPEN, VoiceButton.MUTE, VoiceButton.CLOSE), taps)
    }
}
