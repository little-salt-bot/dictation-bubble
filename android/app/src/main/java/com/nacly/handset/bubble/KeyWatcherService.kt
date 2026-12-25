package com.nacly.handset.bubble

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.nacly.handset.Settings
import com.nacly.handset.pulseFactor

/**
 * Watches for the keyboard window and owns the bubble window.
 *
 * The bubble is a TYPE_ACCESSIBILITY_OVERLAY window. An enabled accessibility
 * service may add that type without the "Display over other apps" grant, so this
 * is the only special permission the app asks for.
 */
class KeyWatcherService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val busListener: (BubbleState) -> Unit = { state -> bubble?.state = state }
    private var bubble: BubbleView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var keyboardVisible = false
    private var pending: Runnable? = null
    // Set by Settings > Test bubble: the bubble is on screen with no keyboard behind
    // it, so the keyboard rule must not remove it straight away. Times out instead.
    private var manual = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo
        Log.i(TAG, "connected flags=${info?.flags} events=${info?.eventTypes}")
        // Set the flags at runtime as well as in the XML. Without
        // FLAG_RETRIEVE_INTERACTIVE_WINDOWS getWindows() is empty, and some
        // builds drop the XML values on a rebind.
        runCatching {
            serviceInfo = serviceInfo?.also { info ->
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                info.notificationTimeout = 100
            }
        }.onFailure { Log.e(TAG, "serviceInfo update failed: ${it.message}") }
        DictationBus.observe(busListener)
        if (!Settings.load(this).bubbleKeyboardOnly) showBubble()
        // Belt and braces: the fallback poll below is cheap (one binder call per
        // half second) and guarantees the bubble appears even when a build stops
        // delivering TYPE_WINDOWS_CHANGED to accessibility services.
        handler.postDelayed(poll, 500)
    }

    private val poll = object : Runnable {
        override fun run() {
            val visible = runCatching {
                windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrNull()
            if (visible != null) onKeyboard(visible, "poll")
            handler.postDelayed(this, 500)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val list = runCatching { windows }.getOrNull()
        val visible = if (list != null && list.isNotEmpty()) {
            list.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } else {
            event.className?.toString() == "android.inputmethodservice.SoftInputWindow"
        }
        onKeyboard(visible, "event ${event.eventType}")
    }

    private fun onKeyboard(visible: Boolean, source: String) {
        if (visible == keyboardVisible) return
        keyboardVisible = visible
        Log.i(TAG, "keyboard ${if (visible) "shown" else "hidden"} via $source windows=${windowTypes()}")
        val settings = Settings.load(this)
        // The bubble is about to be tapped: load the model now so the take does not
        // wait for a 600 MB load. Runs on its own thread; no-op once loaded.
        if (visible && settings.bubbleEnabled) DictationService.warmUp(this)
        if (!settings.bubbleKeyboardOnly) return
        pending?.let { handler.removeCallbacks(it) }
        val action = Runnable {
            if (keyboardVisible) {
                showBubble()
            } else if (!manual) {
                hideBubble()
            }
        }
        pending = action
        // Debounce: opening the keyboard sends a burst of window events.
        handler.postDelayed(action, 250)
    }

    private fun windowTypes(): String {
        val list = runCatching { windows }.getOrNull() ?: return "none"
        return list.joinToString(",") { "${it.type}:${it.root?.packageName}" }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        manual = false
        hideBubble()
        DictationBus.forget(busListener)
        if (instance === this) instance = null
        super.onDestroy()
    }

    private val manualHide = Runnable {
        if (!keyboardVisible) {
            manual = false
            hideBubble()
        } else {
            manual = false
        }
    }

    /** Re-evaluates the bubble after a take, when the old keyboard comes back. */
    fun refreshBubble() {
        if (keyboardVisible) showBubble() else hideBubble()
    }

    /** Settings > Test bubble: draw it now for 8 seconds, then remove it. */
    fun showBubbleNow() {
        showBubble()
        if (bubble == null) return
        manual = true
        handler.removeCallbacks(manualHide)
        handler.postDelayed(manualHide, 8_000)
        Log.i(TAG, "test bubble shown, hides in 8s")
    }

    private fun showBubble() {
        if (bubble != null) return
        // The take panel already fills the keyboard space for this take.
        if (ConfideImeService.transient) {
            Log.i(TAG, "bubble skipped: take panel is up")
            return
        }
        val settings = Settings.load(this)
        if (!settings.bubbleEnabled) {
            Log.i(TAG, "bubble disabled in settings")
            return
        }
        val view = BubbleView(
            this,
            pulseFactor(settings.bubblePulse),
            settings.bubbleSize,
        ) { toggleDictation() }
        view.onLongPress = { cancelDictation() }
        view.state = DictationBus.state
        view.contentDescription = "Dictate"
        val density = resources.displayMetrics.density
        val wm = getSystemService(WindowManager::class.java)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                // Without NO_LIMITS the window manager clamps x so the whole window
                // stays on screen, which leaves the bubble a windowRadius inset.
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            alpha = settings.bubbleOpacity
            // TOP|START keeps the window anchored to the screen, not to the IME
            // inset frame. The keyboard shown during a take changes that frame,
            // so centre gravity moved the bubble with it.
            gravity = Gravity.TOP or Gravity.START
            val metrics = resources.displayMetrics
            val disc = view.visibleHalf
            val cx = if (settings.bubbleX >= 0) settings.bubbleX + disc else 12 * density + disc
            val cy = if (settings.bubbleY >= 0) {
                settings.bubbleY + disc
            } else {
                metrics.heightPixels * 0.30f + disc
            }
            // Set an explicit size and top-left in one layout update. Mixing a
            // size change with a second position update caused a one-frame jump
            // as the recording pulse window grew or shrank.
            val half = view.windowHalf
            width = (half * 2).toInt()
            height = (half * 2).toInt()
            x = (cx - half).toInt()
            y = (cy - half).toInt()
        }
        view.onWindowMetricsChanged = { newHalf ->
            val currentLp = bubbleLp
            if (currentLp != null && bubble === view) {
                resizeBubble(view, currentLp, wm, newHalf)
            }
        }
        view.onDrag = { dx, dy ->
            lp.x += dx.toInt()
            lp.y += dy.toInt()
            runCatching { wm.updateViewLayout(view, lp) }
        }
        view.onDrop = {
            snapAndSave(lp, view, wm)
        }
        runCatching { wm.addView(view, lp) }.onFailure {
            Log.e(TAG, "addView refused: ${it.message}")
            return
        }
        bubble = view
        bubbleLp = lp
        // A saved spot from another orientation or a smaller screen can be off-screen.
        view.post { clampToScreen(lp, view, wm) }
        Log.i(TAG, "bubble added at ${lp.x},${lp.y}")
    }

    /** Resize the overlay in one transaction, keeping the visible disc centred. */
    private fun resizeBubble(
        view: BubbleView,
        lp: WindowManager.LayoutParams,
        wm: WindowManager,
        newHalf: Float,
    ) {
        val cx = lp.x + lp.width / 2f
        val cy = lp.y + lp.height / 2f
        lp.width = (newHalf * 2).toInt()
        lp.height = (newHalf * 2).toInt()
        lp.x = (cx - newHalf).toInt()
        lp.y = (cy - newHalf).toInt()
        runCatching { wm.updateViewLayout(view, lp) }
    }

    /** Edge-snaps the bubble, keeps it on screen, and saves the spot for next time. */
    private fun snapAndSave(
        lp: WindowManager.LayoutParams,
        view: BubbleView,
        wm: WindowManager,
    ) {
        val metrics = resources.displayMetrics
        val disc = view.visibleHalf
        val half = lp.width / 2f
        val cx = lp.x + half
        val cy = lp.y + lp.height / 2f
        val snappedCx = if (cx < metrics.widthPixels / 2f) disc else metrics.widthPixels - disc
        lp.x = (snappedCx - half).toInt()
        clampToScreen(lp, view, wm)
        val settings = Settings.load(this).copy(
            bubbleX = (snappedCx - disc).toInt(),
            bubbleY = (cy - disc).toInt(),
        )
        Settings.save(this, settings)
        Log.i(TAG, "bubble placed at ${lp.x},${lp.y}")
    }

    private fun clampToScreen(
        lp: WindowManager.LayoutParams,
        view: BubbleView,
        wm: WindowManager,
    ) {
        val metrics = resources.displayMetrics
        val disc = view.visibleHalf
        val halfW = lp.width / 2f
        val halfH = lp.height / 2f
        val maxCx = (metrics.widthPixels - disc).coerceAtLeast(disc)
        val maxCy = (metrics.heightPixels - disc).coerceAtLeast(disc)
        val cx = (lp.x + halfW).coerceIn(disc, maxCx)
        val cy = (lp.y + halfH).coerceIn(disc, maxCy)
        val x = (cx - halfW).toInt()
        val y = (cy - halfH).toInt()
        if (x != lp.x || y != lp.y) {
            lp.x = x
            lp.y = y
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    fun hideBubble() {
        handler.removeCallbacks(manualHide)
        manual = false
        val view = bubble ?: return
        bubble = null
        bubbleLp = null
        runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(view) }
        Log.i(TAG, "bubble removed")
    }

    private fun toggleDictation() {
        val intent = Intent(this, DictationService::class.java).setAction(DictationService.ACTION_TOGGLE)
        try {
            startForegroundService(intent)
        } catch (t: Throwable) {
            // Android 15 may refuse a microphone foreground start from a background
            // window. A visible activity is allowed, so the gate does the start.
            Log.e(TAG, "direct start refused: ${t.message}")
            startActivity(
                Intent(this, GateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Long press on the bubble: stop the take and throw the audio away.
     *
     * Only while recording. A cancel that arrives when the service is not running
     * would start it, and a foreground start with nothing to show is refused.
     */
    private fun cancelDictation() {
        if (DictationBus.state != BubbleState.Recording) return
        runCatching {
            startService(
                Intent(this, DictationService::class.java).setAction(DictationService.ACTION_CANCEL)
            )
        }.onFailure { Log.e(TAG, "cancel refused: ${it.message}") }
    }

    fun insert(text: String, mode: String, clearAfterPaste: Boolean): String =
        Inserter.insert(text, this, this, mode, clearAfterPaste)

    companion object {
        private const val TAG = "KeyWatcherService"

        @Volatile var instance: KeyWatcherService? = null
            private set
    }
}
