package com.phoneuse.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import com.phoneuse.app.AppGraph
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import com.phoneuse.voice.HandsFreeService
import com.phoneuse.voice.ListeningMode
import com.phoneuse.voice.ListeningState
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Small accessibility windows only. The rest of the screen is touchable by the foreground app. */
internal class ListeningOverlay(private val service: PhoneUseAccessibilityService) {
    private val wm = checkNotNull(service.getSystemService(WindowManager::class.java))
    private var mode = ListeningMode.HIDDEN
    private var compact = false
    private var right = true
    private var fraction: Float? = null
    private var current: View? = null
    private var closeTarget: VoiceControl? = null
    private var slide: ValueAnimator? = null

    fun show(next: ListeningMode) {
        if (next == mode && current != null) return
        if (next != ListeningMode.COMMAND || mode != ListeningMode.REPLY) {
            compact = next == ListeningMode.FOLLOW_UP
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
        val params = window(if (compact) area.diameter else area.barWidth, area.diameter).apply {
            x = insets.left + if (compact) area.docked(right) else area.barX
            y = insets.top + if (compact) fraction?.let(area::restored) ?: area.bottom else area.bottom
        }
        val view = if (compact) {
            ListeningOrb(service, true, mode).apply {
                setOnClickListener { compact = false; layout() }
                enableDragging(this, params, area, insets.left, insets.top)
            }
        } else {
            ListeningBar(service, mode, ::onButton) {
                compact = true
                layout()
            }
        }
        try {
            wm.addView(view, params)
            current = view
            view.alpha = 0f
            view.scaleX = .91f
            view.scaleY = .91f
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(155).start()
        } catch (_: WindowManager.BadTokenException) {
            // The accessibility connection ended during the handoff. A new owner attaches on reconnect.
        } catch (_: SecurityException) {
            // Access was revoked. The voice service observes the same change and releases the mic.
        }
    }

    private fun onButton(icon: VoiceButton) {
        when (icon) {
            VoiceButton.NEW -> HandsFreeService.newConversation()
            VoiceButton.OPEN -> {
                val conversation = HandsFreeService.followUps.value?.let { AppGraph.runner.followUpConversation(it) }
                runCatching {
                    if (conversation != null) MainActivity.open(service, conversation)
                    else service.startActivity(Intent(service, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }.onFailure { Toast.makeText(service, "Could not open chat", Toast.LENGTH_SHORT).show() }
                if (mode != ListeningMode.MUTED) {
                    compact = true
                    layout()
                }
            }
            VoiceButton.MUTE -> ListeningState.mute(true)
            VoiceButton.RESUME -> HandsFreeService.wakeFromButton()
            VoiceButton.CLOSE -> HandsFreeService.stopListening(service)
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun window(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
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
            if (orb.isAttachedToWindow) wm.updateViewLayout(orb, params)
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
                    if (!moving && hypot(dx, dy) > slop) {
                        moving = true
                        showTarget(area, left, top)
                    }
                    if (moving) {
                        move(downX + dx.roundToInt(), downY + dy.roundToInt())
                        val inside = area.overClose(params.x - left, params.y - top)
                        if (inside && closeTarget?.isPressed == false) {
                            orb.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        closeTarget?.isPressed = inside
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    val dismiss = released && moving && closeTarget?.isPressed == true
                    hideTarget()
                    when {
                        dismiss -> onButton(VoiceButton.CLOSE)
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

    private fun showTarget(area: ListeningBounds, left: Int, top: Int) {
        val target = VoiceControl(service, VoiceButton.CLOSE, target = true)
        val params = window(area.targetSize, area.targetSize).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            x = left + area.targetX
            y = top + area.targetY
        }
        runCatching { wm.addView(target, params) }.onSuccess {
            closeTarget = target
            target.scaleX = .55f
            target.scaleY = .55f
            target.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
        }
    }

    private fun hideTarget() {
        closeTarget?.let { runCatching { wm.removeView(it) } }
        closeTarget = null
    }

    private fun detach() {
        slide?.cancel()
        slide = null
        hideTarget()
        current?.let { runCatching { wm.removeView(it) } }
        current = null
    }

    fun close() {
        mode = ListeningMode.HIDDEN
        detach()
    }
}
