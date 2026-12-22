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
    private val busListener: (BubbleState) -> Unit = { state ->
        bubble?.state = state
        fitForPulse(state)
    }
    private var bubble: BubbleView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    /** Where the bubble sat before a take slid it in, so it can go back. */
    private var pulseFrom: Pair<Int, Int>? = null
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
        val view = BubbleView(this, pulseFactor(settings.bubblePulse)) { toggleDictation() }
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Saved as the disc's left edge, so the invisible window border never
            // pushes the saved value negative.
            val margin = view.windowMargin.toInt()
            x = if (settings.bubbleX >= 0) settings.bubbleX - margin else (12 * density).toInt()
            y = if (settings.bubbleY >= 0) {
                settings.bubbleY
            } else {
                (resources.displayMetrics.heightPixels * 0.30f).toInt()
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

    /** Edge-snaps the bubble, keeps it on screen, and saves the spot for next time. */
    private fun snapAndSave(
        lp: WindowManager.LayoutParams,
        view: BubbleView,
        wm: WindowManager,
    ) {
        val screenWidth = resources.displayMetrics.widthPixels
        // Snap the disc, not the window: the window carries an invisible border that
        // grows with the pulse level.
        val margin = view.windowMargin.toInt()
        lp.x = if (lp.x + view.width / 2 < screenWidth / 2) {
            -margin
        } else {
            screenWidth - view.width + margin
        }
        clampToScreen(lp, view, wm)
        val settings = Settings.load(this).copy(
            bubbleX = lp.x + margin,
            bubbleY = lp.y + margin,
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
        val margin = view.windowMargin.toInt()
        // Measure the disc: the window may hang off the edge by its invisible border.
        val disc = if (view.width > 0) view.width - 2 * margin else (56 * metrics.density).toInt()
        val maxX = (metrics.widthPixels - disc - margin).coerceAtLeast(-margin)
        val maxY = (metrics.heightPixels - disc - margin).coerceAtLeast(-margin)
        val x = lp.x.coerceIn(-margin, maxX)
        val y = lp.y.coerceIn(-margin, maxY)
        if (x != lp.x || y != lp.y) {
            lp.x = x
            lp.y = y
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    /**
     * The pulse needs room. While recording, slid the whole window on screen so the
     * growing icon is not clipped by the edge; put it back at rest.
     */
    private fun fitForPulse(state: BubbleState) {
        val view = bubble ?: return
        val lp = bubbleLp ?: return
        val wm = getSystemService(WindowManager::class.java)
        if (state == BubbleState.Recording) {
            val metrics = resources.displayMetrics
            val x = lp.x.coerceIn(0, (metrics.widthPixels - view.width).coerceAtLeast(0))
            val y = lp.y.coerceIn(0, (metrics.heightPixels - view.height).coerceAtLeast(0))
            if (x != lp.x || y != lp.y) {
                pulseFrom = lp.x to lp.y
                lp.x = x
                lp.y = y
                runCatching { wm.updateViewLayout(view, lp) }
            }
        } else {
            pulseFrom?.let { (x, y) ->
                pulseFrom = null
                lp.x = x
                lp.y = y
                runCatching { wm.updateViewLayout(view, lp) }
            }
        }
    }

    fun hideBubble() {
        handler.removeCallbacks(manualHide)
        manual = false
        val view = bubble ?: return
        bubble = null
        bubbleLp = null
        pulseFrom = null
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
