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
    @Test fun blueOrbRendersAndTracksAllModesWithoutStopButtons() {
        val context = RuntimeEnvironment.getApplication()
        val orb = ListeningOrb(context, ListeningMode.COMMAND)
        val exact = View.MeasureSpec.EXACTLY
        orb.measure(View.MeasureSpec.makeMeasureSpec(104, exact), View.MeasureSpec.makeMeasureSpec(104, exact))
        orb.layout(0, 0, 104, 104)

        val bitmap = Bitmap.createBitmap(576, 304, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(38, 39, 45))

        val modes = listOf(ListeningMode.COMMAND, ListeningMode.TASK, ListeningMode.SPEAKING, ListeningMode.FOLLOW_UP)
        for ((index, mode) in modes.withIndex()) {
            orb.setMode(mode)
            assertFalse(orb.contentDescription.isNullOrEmpty())
            canvas.save()
            canvas.translate(27f + 139f * index, 26f)
            orb.draw(canvas)
            canvas.restore()
        }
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

        assertTrue(Color.blue(bitmap.getPixel(79, 121)) > 120)
        assertTrue(Color.blue(bitmap.getPixel(79, 40)) < 55)
        assertTrue(Color.red(bitmap.getPixel(496, 252)) > Color.red(bitmap.getPixel(79, 252)))

        orb.setMode(ListeningMode.MUTED)
        assertTrue(orb.contentDescription.toString().contains("muted", ignoreCase = true))
    }
}
