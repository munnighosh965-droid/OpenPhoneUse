package com.phoneuse.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ReadAloud
import com.phoneuse.app.Source
import com.phoneuse.assist.AssistVoiceActivity
import com.phoneuse.assist.VoiceBridge
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.voice.HandsFreeService
import com.phoneuse.voice.ListeningMode
import com.phoneuse.voice.stopsRunningTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Movable floating blue orb overlay. The rest of the screen stays touchable by the foreground app. */
internal class ListeningOverlay(private val service: PhoneUseAccessibilityService) {
    private val wm = checkNotNull(service.getSystemService(WindowManager::class.java))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mode = ListeningMode.HIDDEN
    private var right = true
    private var fraction: Float? = null
    private var current: ListeningOrb? = null
    private var currentParams: WindowManager.LayoutParams? = null
    private var slide: ValueAnimator? = null
    private var captureDepth = 0
    private var passThroughDepth = 0
    private var voiceRequest: Int? = null

    fun show(next: ListeningMode) {
        if (next == ListeningMode.HIDDEN) {
            mode = next
            detach()
            return
        }
        val existing = current
        if (existing != null) {
            mode = next
            existing.setMode(next)
            return
        }
        mode = next
        layout()
    }

    fun layout() {
        detach()
        if (mode == ListeningMode.HIDDEN) return
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val area = ListeningBounds(
            (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1),
            (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1),
            service.resources.displayMetrics.density,
        )
        val hidden = captureDepth > 0 || passThroughDepth > 0
        val params = window(area.diameter, area.diameter, hidden).apply {
            x = insets.left + area.docked(right)
            y = insets.top + (fraction?.let(area::restored) ?: area.bottom)
        }
        val orb = ListeningOrb(service, mode).apply {
            setOnClickListener { onOrbTap() }
            enableDragging(this, params, area, insets.left, insets.top)
        }
        try {
            service.idleWaiter.ownWindowsChanged()
            wm.addView(orb, params)
            current = orb
            currentParams = params
            if (hidden) {
                orb.alpha = 0f
            } else {
                orb.alpha = 0f
                orb.scaleX = .91f
                orb.scaleY = .91f
                orb.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(155).start()
            }
        } catch (_: WindowManager.BadTokenException) {
            // The accessibility connection ended during the handoff. A new owner attaches on reconnect.
        } catch (_: SecurityException) {
            // Access was revoked. The voice service observes the same change and releases the mic.
        }
    }

    fun captureView(): View? = current

    fun isInOrb(x: Int, y: Int): Boolean {
        val orb = current ?: return false
        if (!orb.isAttachedToWindow || orb.alpha == 0f) return false
        val loc = IntArray(2)
        orb.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + orb.width, loc[1] + orb.height).contains(x, y)
    }

    fun setCaptureHidden(hidden: Boolean) {
        captureDepth = if (hidden) captureDepth + 1 else (captureDepth - 1).coerceAtLeast(0)
        applyVisibility()
    }

    fun setPassThroughHidden(hidden: Boolean) {
        passThroughDepth = if (hidden) passThroughDepth + 1 else (passThroughDepth - 1).coerceAtLeast(0)
        applyVisibility()
    }

    private fun applyVisibility() {
        val orb = current ?: return
        val params = currentParams ?: return
        val hidden = captureDepth > 0 || passThroughDepth > 0
        if (hidden) orb.animate().cancel()
        params.flags = if (hidden) BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else BASE_FLAGS
        orb.alpha = if (hidden) 0f else 1f
        updateOrbLayout(orb, params)
    }

    private fun updateOrbLayout(orb: View, params: WindowManager.LayoutParams) {
        if (!orb.isAttachedToWindow) return
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.updateViewLayout(orb, params)
        } catch (_: RuntimeException) {
            // Window already detached or connection ended.
        }
    }

    private fun onOrbTap() {
        val wasSpeaking = ReadAloud.speaking.value
        if (wasSpeaking) ReadAloud.stop()
        when {
            HandsFreeService.active.value -> HandsFreeService.wakeFromButton()
            wasSpeaking || AppGraph.runner.running.value -> startOrbVoice()
        }
    }

    private fun startOrbVoice() {
        if (voiceRequest != null) return
        var requestId = -1
        val id = VoiceBridge.request { text ->
            if (voiceRequest == requestId) voiceRequest = null
            val spoken = text?.trim()?.takeIf { it.isNotEmpty() } ?: return@request
            scope.launch {
                if (AppGraph.runner.running.value) {
                    if (stopsRunningTask(spoken)) {
                        AppGraph.runner.stop()
                        return@launch
                    }
                    if (AppGraph.runner.steerOrAnswerOverlay(spoken)) return@launch
                    withTimeoutOrNull(2_500L) { AppGraph.runner.running.first { !it } }
                }
                AppGraph.runner.send(AppGraph.runner.activeConversation.value, spoken, Source.ASSIST)
            }
        }
        requestId = id
        voiceRequest = id
        runCatching {
            service.startActivity(
                Intent(service, AssistVoiceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(AssistVoiceActivity.EXTRA_BRIDGE_SESSION, id)
                    .putExtra(AssistVoiceActivity.EXTRA_AUTO_FINISH, true),
            )
        }.onFailure {
            VoiceBridge.deliver(id, null)
            voiceRequest = null
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun window(w: Int, h: Int, hidden: Boolean) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        if (hidden) BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else BASE_FLAGS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Absolute coordinates match raw touch positions, including on RTL phones.
        gravity = Gravity.TOP or Gravity.LEFT
        setFitInsetsTypes(0)
        title = "Jarvis voice"
    }

    @SuppressLint("ClickableViewAccessibility") // A stationary release calls performClick for TalkBack.
    private fun enableDragging(
        orb: View,
        params: WindowManager.LayoutParams,
        area: ListeningBounds,
        left: Int,
        top: Int,
    ) {
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var x0 = 0f
        var y0 = 0f
        var downX = 0
        var downY = 0
        var moving = false
        fun move(x: Int, y: Int) {
            params.x = left + area.x(x)
            params.y = top + area.y(y)
            updateOrbLayout(orb, params)
        }
        orb.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    slide?.cancel()
                    moving = false
                    x0 = event.rawX
                    y0 = event.rawY
                    downX = params.x - left
                    downY = params.y - top
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - x0
                    val dy = event.rawY - y0
                    if (!moving && hypot(dx, dy) > slop) moving = true
                    if (moving) move(downX + dx.roundToInt(), downY + dy.roundToInt())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    when {
                        !moving && released -> orb.performClick()
                        moving -> {
                            val x = params.x - left
                            val y = params.y - top
                            right = area.right(x)
                            fraction = area.heightFraction(y)
                            slide = ValueAnimator.ofInt(x, area.docked(right)).apply {
                                duration = 190L
                                interpolator = DecelerateInterpolator()
                                addUpdateListener { move(it.animatedValue as Int, y) }
                                start()
                            }
                        }
                    }
                    moving = false
                }
            }
            true
        }
    }

    private fun detach() {
        slide?.cancel()
        slide = null
        current?.let {
            service.idleWaiter.ownWindowsChanged()
            try {
                wm.removeView(it)
            } catch (_: RuntimeException) {
                // Window already detached or connection ended.
            }
        }
        current = null
        currentParams = null
    }

    fun close() {
        mode = ListeningMode.HIDDEN
        voiceRequest?.let(VoiceBridge::interrupt)
        voiceRequest = null
        scope.cancel()
        detach()
    }

    private companion object {
        const val BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    }
}
