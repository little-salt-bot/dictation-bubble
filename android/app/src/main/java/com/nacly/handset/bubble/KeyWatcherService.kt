package com.nacly.handset.bubble

import android.accessibilityservice.AccessibilityService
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

/**
 * Watches for the keyboard window and owns the bubble window.
 *
 * The bubble is a TYPE_ACCESSIBILITY_OVERLAY window. An enabled accessibility
 * service may add that type without the "Display over other apps" grant, so this
 * is the only special permission the app asks for. Bubbles need this service for
 * keyboard detection anyway.
 */
class KeyWatcherService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var bubble: BubbleView? = null
    private var keyboardVisible = false
    private var pending: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "connected")
        DictationBus.listener = { state -> bubble?.state = state }
        if (!Settings.load(this).bubbleKeyboardOnly) showBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val visible = runCatching {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrDefault(false)
        if (visible == keyboardVisible) return
        keyboardVisible = visible
        Log.i(TAG, "keyboard ${if (visible) "shown" else "hidden"}")
        val settings = Settings.load(this)
        if (!settings.bubbleKeyboardOnly) return
        pending?.let { handler.removeCallbacks(it) }
        val action = Runnable {
            if (keyboardVisible) showBubble() else hideBubble()
        }
        pending = action
        // Debounce: opening the keyboard sends a burst of window events.
        handler.postDelayed(action, 250)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        hideBubble()
        DictationBus.listener = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun showBubble() {
        if (bubble != null) return
        val settings = Settings.load(this)
        if (!settings.bubbleEnabled) return
        val view = BubbleView(this) { toggleDictation() }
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
            x = (12 * density).toInt()
            y = (resources.displayMetrics.heightPixels * 0.30f).toInt()
        }
        view.onDrag = { dx, dy ->
            lp.x += dx.toInt()
            lp.y += dy.toInt()
            runCatching { wm.updateViewLayout(view, lp) }
        }
        view.onDrop = {
            val screenWidth = resources.displayMetrics.widthPixels
            lp.x = if (lp.x + view.width / 2 < screenWidth / 2) 0 else screenWidth - view.width
            runCatching { wm.updateViewLayout(view, lp) }
        }
        runCatching { wm.addView(view, lp) }.onFailure {
            Log.e(TAG, "addView refused: ${it.message}")
            return
        }
        bubble = view
    }

    private fun hideBubble() {
        val view = bubble ?: return
        bubble = null
        runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(view) }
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

    fun insert(text: String, mode: String): String = Inserter.insert(text, this, this, mode)

    companion object {
        private const val TAG = "KeyWatcherService"

        @Volatile var instance: KeyWatcherService? = null
            private set
    }
}
