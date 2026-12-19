package com.phoneuse.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ThemeMode
import com.phoneuse.assist.AssistVoiceActivity
import com.phoneuse.assist.VoiceBridge
import com.phoneuse.screen.Bounds
import com.phoneuse.service.OverlayHooks
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.chat.PanelDraft
import com.phoneuse.ui.theme.PhoneUseTheme
import com.phoneuse.ui.theme.isDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Two accessibility-overlay windows: touch-mark visual layer (non-touchable, no screen border) and the
 * prompt-card dock (shown only for confirmations, questions, and hand-off cards; the blue orb in
 * [ListeningOverlay] serves as the running overlay indicator). Screen touches outside active cards remain
 * unlocked while the agent works. All window mutations happen on the main thread.
 */
class OverlayManager(private val service: PhoneUseAccessibilityService) : OverlayHooks, CardSink {

    override val state = MutableStateFlow(AgentUiState())

    private val _shownFlow = MutableStateFlow(false)
    val shownFlow: StateFlow<Boolean> = _shownFlow.asStateFlow()

    /** Bumped to ask the dock to drop text-field focus; the dock clears focus on every change. */
    private val focusClears = MutableStateFlow(0)

    var onSteer: (String) -> Boolean = { false }
    override var onCardResult: (id: Long, result: String) -> Boolean = { _, _ -> false }
    override var onClosed: () -> Unit = {}

    @Volatile
    override var isClosed = false
        private set

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val displayManager = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val main = Handler(Looper.getMainLooper())
    private val owner = OverlayLifecycleOwner()

    private enum class DockMode { NONE, CARD, HANDOFF }

    private var border: ComposeView? = null
    private var dock: ComposeView? = null
    private var borderParams: WindowManager.LayoutParams? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var dockFitInsets = 0
    private var dockMode: DockMode? = null

    @Volatile
    private var shown = false
    private var inputFocusable = false
    private var handoffId: Long? = null
    private var handoffAtBottom = false
    private var movedFrom: Bounds? = null
    private var handoffWindows = HandoffWindows()
    private var handoffSize by mutableStateOf<IntSize?>(null)

    private var dockAtTop by mutableStateOf(false)
    private val dockGravity get() = if (dockAtTop) Gravity.TOP else Gravity.BOTTOM
    private var dockHideDepth = 0
    private var captureDepth = 0

    /** While the voice sheet is up for the dock's 🎤: the dock hides and touches pass to it. */
    private var voiceRequest: Int? = null
    private val listening: Boolean get() = voiceRequest != null
    private var closing = false
    private var panelDraft: PanelDraft? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (shown) relayout()
        }
    }

    /**
     * Adds the overlay's windows. Throws when the system refuses them (BadTokenException while the service is
     * between connections); then nothing stays added and a later show() tries again.
     */
    fun show(conversationId: Long? = null) = onMain {
        if (shown || isClosed) return@onMain
        shown = true
        _shownFlow.value = true
        closing = false
        owner.resume()
        try {
            addWindows(conversationId)
        } catch (e: RuntimeException) {
            hide()
            throw e
        }
    }

    private fun addWindows(conversationId: Long?) {
        val gp = fullScreenParams()
        val borderView = composeView {
            val marks by touches.collectAsState()
            TouchMarks(marks)
        }
        wm.addView(borderView, gp)
        border = borderView
        borderParams = gp

        val initialCard = state.value.card
        val initialMode = dockModeFor(initialCard)
        val dp = WindowManager.LayoutParams(
            if (initialMode == DockMode.CARD) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            DOCK_BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = when (initialMode) {
                DockMode.NONE -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                DockMode.CARD -> dockGravity
                DockMode.HANDOFF -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
            @Suppress("DEPRECATION") // the replacement (setFitInsetsTypes) does not cover IME resizing on API 30
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            title = "PhoneUse dock"
        }
        dockMode = null
        val draft = PanelDraft(conversationId)
        panelDraft = draft
        val dockView = composeView {
            val s by state.collectAsState()
            val clears by focusClears.collectAsState()
            val handoff = s.card as? DockCard.HandOff
            SideEffect { syncDockMode(s.card) }
            DockContent(
                state = s,
                draft = draft.value,
                onDraftChange = { draft.value = it },
                focusClears = clears,
                onSubmit = { card ->
                    shown && !closing && card == state.value.card && draft.submit { text ->
                        submitDockText(card, text, onCardResult, onSteer)
                    }
                },
                onCardResult = { id, result -> onCardResult(id, result) },
                onInputFocus = { setInputFocusable(it) },
                onVoice = { startVoice(draft::appendSpeech) },
                onMoveHandoff = {
                    if (handoff != null && state.value.card == handoff) moveHandoff()
                },
                handoffSize = handoffSize,
                atTop = dockAtTop,
                onMovePanel = {
                    if (shown && !closing && state.value.card.let { it != null && it !is DockCard.HandOff } && handoffId == null) {
                        dockAtTop = !dockAtTop
                        dp.gravity = dockGravity
                        applyState()
                    }
                },
            )
        }
        wm.addView(dockView, dp)
        dock = dockView
        dockParams = dp
        dockFitInsets = dp.fitInsetsTypes
        dockView.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) positionHandoff()
        }

        displayManager.registerDisplayListener(displayListener, main)
        syncDockMode(initialCard)
        applyState()
    }

    fun hide() = onMain {
        if (!shown) return@onMain
        shown = false
        _shownFlow.value = false
        displayManager.unregisterDisplayListener(displayListener)
        for (v in listOfNotNull(dock, border)) runCatching { wm.removeView(v) }
        dock = null
        border = null
        borderParams = null
        dockParams = null
        inputFocusable = false
        voiceRequest?.let(VoiceBridge::interrupt)
        voiceRequest = null
        panelDraft?.close()
        panelDraft = null
        handoffId = null
        dockMode = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        owner.pause()
    }

    /** On a normal return to chat let the current phrase finish before taking its microphone away. */
    suspend fun finishInput(runJob: Job) {
        closing = true
        voiceRequest?.let { VoiceBridge.finishForRun(it, runJob) }
    }

    private fun startVoice(append: (String) -> Unit) = onMain {
        if (!shown || closing || listening) return@onMain
        dropInputFocus()
        val id = VoiceBridge.request { text ->
            onMain {
                if (voiceRequest != VoiceBridge.activeSession.value) {
                    voiceRequest = null
                    applyState()
                }
                if (!text.isNullOrBlank()) append(text)
            }
        }
        voiceRequest = id
        applyState()
        try {
            service.startActivity(
                Intent(service, AssistVoiceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(AssistVoiceActivity.EXTRA_BRIDGE_SESSION, id),
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "voice input could not start", e)
            VoiceBridge.deliver(id, null)
        }
    }

    /** Final teardown: fails any open card request, hides the windows and ends the lifecycle for good. */
    fun destroy() {
        if (!isClosed) {
            isClosed = true
            onClosed()
        }
        onMain {
            hide()
            owner.destroy()
        }
    }


    /** Screen touches stay unlocked while the agent runs; kept for [CardSink] compatibility. */
    override fun setBlocking(enabled: Boolean) = Unit

    override suspend fun <T> passThrough(starts: List<Pair<Int, Int>>, block: suspend () -> T): T {
        val orb = service.listeningOverlay
        if (!shown && orb?.captureView() == null) return block()
        var hidesDock = false
        var hidesOrb = false
        try {
            // Not cancellable: the counters and the finally below must stay balanced.
            withContext(NonCancellableMain) {
                dropInputFocus()
                hidesDock = shown && starts.any { (x, y) -> isInDock(x, y) }
                hidesOrb = starts.any { (x, y) -> orb?.isInOrb(x, y) == true }
                if (hidesDock) {
                    dockHideDepth++
                    applyState()
                }
                if (hidesOrb) {
                    orb?.setPassThroughHidden(true)
                }
            }
            val hiddenViews = listOfNotNull(
                dock.takeIf { hidesDock },
                orb?.captureView().takeIf { hidesOrb },
            )
            if (hiddenViews.isNotEmpty()) {
                awaitFramesCommitted(hiddenViews)
                delay(APPLY_DELAY_MS)
            }
            return block()
        } finally {
            if (hidesDock || hidesOrb) {
                withContext(NonCancellableMain) {
                    if (hidesDock) {
                        dockHideDepth = (dockHideDepth - 1).coerceAtLeast(0)
                        applyState()
                    }
                    if (hidesOrb) {
                        orb?.setPassThroughHidden(false)
                    }
                }
            }
        }
    }

    override suspend fun <T> hiddenForCapture(block: suspend () -> T): T {
        val orb = service.listeningOverlay
        if (!shown && orb?.captureView() == null) return block()
        var entered = false
        try {
            withContext(NonCancellableMain) {
                captureDepth++
                entered = true
                applyState()
                orb?.setCaptureHidden(true)
            }
            // The dock, orb, and marks must be gone from the screen, not just marked hidden: wait for their next frame.
            awaitFramesCommitted(listOfNotNull(dock, border, orb?.captureView()))
            delay(APPLY_DELAY_MS)
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellableMain) {
                    captureDepth = (captureDepth - 1).coerceAtLeast(0)
                    applyState()
                    orb?.setCaptureHidden(false)
                }
            }
        }
    }

    /** Waits (at most [APPLIED_TIMEOUT_MS]) until each of [views] committed its next frame. */
    private suspend fun awaitFramesCommitted(views: List<View>) {
        if (views.isEmpty()) return
        withTimeoutOrNull(APPLIED_TIMEOUT_MS) {
            for (v in views) {
                suspendCancellableCoroutine<Unit> { cont ->
                    onMain {
                        v.viewTreeObserver.registerFrameCommitCallback { if (cont.isActive) cont.resume(Unit) }
                        v.invalidate()
                    }
                }
            }
        }
    }

    /** Touch marks the border layer draws (see [TouchMarks]); each removes itself after [TOUCH_MARK_MS]. */
    val touches = MutableStateFlow<List<TouchMark>>(emptyList())
    private var touchIds = 0L

    override fun showTouch(x: Int, y: Int, x2: Int?, y2: Int?, long: Boolean) {
        onMain {
            if (!shown) return@onMain
            val mark = TouchMark(++touchIds, x, y, x2, y2, long)
            touches.value = touches.value + mark
            main.postDelayed({ touches.value = touches.value - mark }, TOUCH_MARK_MS + if (long) 300 else 0)
        }
    }

    override suspend fun releaseInputFocus() {
        if (!shown) return
        val changed = withContext(NonCancellableMain) { dropInputFocus() }
        if (changed) delay(APPLY_DELAY_MS)
    }

    /** Main thread. Makes the dock non-focusable again and clears its text-field focus. True if it was focusable. */
    private fun dropInputFocus(): Boolean {
        focusClears.value++
        if (!inputFocusable) return false
        inputFocusable = false
        applyState()
        return true
    }

    private fun isInDock(x: Int, y: Int): Boolean {
        val d = dock ?: return false
        if (dockMode == DockMode.NONE || d.visibility != View.VISIBLE || d.alpha == 0f) return false
        val loc = IntArray(2)
        d.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + d.width, loc[1] + d.height).contains(x, y)
    }

    private fun setInputFocusable(focusable: Boolean) {
        if (focusable && state.value.card.let { it == null || it is DockCard.HandOff }) return
        if (inputFocusable == focusable) return
        inputFocusable = focusable
        applyState()
    }

    private fun dockModeFor(card: DockCard?): DockMode = when (card) {
        null -> DockMode.NONE
        is DockCard.HandOff -> DockMode.HANDOFF
        is DockCard.Confirm, is DockCard.Ask -> DockMode.CARD
    }

    private fun syncDockMode(card: DockCard?) {
        if (!shown) return
        val params = dockParams ?: return
        val mode = dockModeFor(card)
        val nextHandoffId = (card as? DockCard.HandOff)?.id
        if (mode == dockMode && nextHandoffId == handoffId) return
        dockMode = mode
        handoffId = nextHandoffId
        handoffAtBottom = false
        movedFrom = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        params.y = 0
        params.x = 0
        when (mode) {
            DockMode.NONE -> {
                inputFocusable = false
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.flags = withFlag(params.flags, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, false)
                params.fitInsetsTypes = dockFitInsets
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            DockMode.CARD -> {
                params.width = WindowManager.LayoutParams.MATCH_PARENT
                params.gravity = dockGravity
                params.flags = withFlag(params.flags, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, false)
                params.fitInsetsTypes = dockFitInsets
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            DockMode.HANDOFF -> {
                inputFocusable = false
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                // Handoff positions use display coordinates. Apply the safe insets once, in positionHandoff.
                params.flags = withFlag(params.flags, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, true)
                params.fitInsetsTypes = 0
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                service.refreshIgnoredWindows()
                positionHandoff()
            }
        }
        applyState()
    }

    /** Window metadata, without reading nodes from a dialog or keyboard that opens during handoff. */
    internal fun onHandoffWindowsChanged(windows: List<AccessibilityWindowInfo>) {
        if (handoffId == null) return
        val next = HandoffWindows.from(windows.map { HandoffWindow(it.id, it.type, it.layer, it.frame()) })
        if (next == handoffWindows) return
        // A dialog or keyboard can replace the controls the user had moved the bar away from.
        if (next.appIds != handoffWindows.appIds || (next.keyboard == null) != (handoffWindows.keyboard == null)) {
            movedFrom = null
            handoffAtBottom = false
        }
        handoffWindows = next
        positionHandoff()
    }

    private fun AccessibilityWindowInfo.frame(): Bounds {
        val r = Rect()
        getBoundsInScreen(r)
        return Bounds(r.left, r.top, r.right, r.bottom)
    }

    private fun moveHandoff() {
        val v = dock ?: return
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        // Even a control absent from the tree can be reached by vacating the current touch region.
        positionHandoff(moveFrom = Bounds(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height))
    }

    private fun positionHandoff(moveFrom: Bounds? = null) {
        if (handoffId == null) return
        val v = dock ?: return
        val p = dockParams ?: return
        val metrics = wm.currentWindowMetrics
        val display = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val area = Bounds(
            display.left + insets.left, display.top + insets.top,
            display.right - insets.right, display.bottom - insets.bottom,
        )
        val ime = handoffWindows.keyboard
        val density = service.resources.displayMetrics.density
        val minHeight = (HANDOFF_BAR_COLLAPSED_DP * density).roundToInt()
        if (moveFrom != null) movedFrom = moveFrom
        val usable = handoffArea(area, ime, minHeight, movedFrom)
        // Bound the expanded instructions as well. Move needs room to uncover the previous footprint.
        handoffSize = IntSize(
            (usable.right - usable.left).coerceAtLeast(0),
            handoffBarMaxHeight(usable.bottom - usable.top, minHeight),
        )
        if (moveFrom != null) {
            handoffAtBottom = moveFrom.centerY <= usable.centerY
        }
        val controls = service.controller.lastShownControls(handoffWindows, display.width(), display.height())
        val dialog = handoffWindows.dialog?.takeUnless { it.contains(usable) }
        val avoid = controls.targets + listOfNotNull(dialog, movedFrom)
        val containers = controls.containers + listOfNotNull(ime?.takeUnless { it.contains(usable) })
        val y = handoffBarTop(
            usable, v.width, v.height, avoid, handoffAtBottom, containers, clearance = (8 * density).roundToInt(),
        ) - display.top
        val x = usable.centerX - display.centerX()
        if (p.x != x || p.y != y) {
            p.x = x
            p.y = y
            update(v, p)
        }
    }

    /** Recomputes flags and visibility of all windows from the current counters. Main thread only. */
    private fun applyState() {
        if (!shown) return
        // Hidden for a capture by alpha, not visibility: the view keeps drawing (an empty frame), so the frame
        // commit that awaitFramesCommitted waits for comes promptly.
        border?.alpha = if (captureDepth > 0) 0f else 1f
        dock?.let { v ->
            val p = dockParams ?: return@let
            p.flags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, !inputFocusable)
            val dockHidden = dockMode == DockMode.NONE || dockHideDepth > 0 || listening
            p.flags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, dockHidden)
            // Hidden by alpha, not visibility, like the border: it keeps drawing, so its frame commit comes promptly.
            v.alpha = if (captureDepth > 0 || dockHidden) 0f else 1f
            update(v, p)
        }
    }

    private fun update(v: View, p: WindowManager.LayoutParams) {
        // The "windows changed" event this causes is ours, not the app's (see IdleWaiter.ownWindowsChanged).
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.updateViewLayout(v, p)
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateViewLayout failed", e)
        }
    }

    /** Re-applies layout params after a display change (fold/unfold, rotation). */
    private fun relayout() {
        positionHandoff()
        border?.let { v -> borderParams?.let { update(v, it) } }
        dock?.let { v -> dockParams?.let { update(v, it) } }
    }

    private fun fullScreenParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "PhoneUse touch marks"
        }

    private fun composeView(content: @androidx.compose.runtime.Composable () -> Unit): ComposeView =
        ComposeView(service).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                // Loaded at process start, long before an overlay can come up; SYSTEM only covers a cold read.
                val mode by AppGraph.themeMode.collectAsState()
                PhoneUseTheme(isDark(mode ?: ThemeMode.SYSTEM)) { content() }
            }
        }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun withFlag(flags: Int, flag: Int, on: Boolean): Int = if (on) flags or flag else flags and flag.inv()

    private companion object {
        /** A run never holds the screen on longer than this, even if the overlay is never hidden. */
        const val TAG = "PhoneUse"
        const val APPLY_DELAY_MS = 32L
        /** The longest a gesture waits for the blocker to stop taking touches (a frame that never comes). */
        const val APPLIED_TIMEOUT_MS = 400L
        /** How long a touch mark stays on screen. */
        const val TOUCH_MARK_MS = 700L
        const val DOCK_BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val NonCancellableMain = Dispatchers.Main + kotlinx.coroutines.NonCancellable
    }
}
