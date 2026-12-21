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

/**
 * Watches for the keyboard window and owns the bubble window.
 *
 * The bubble is a TYPE_ACCESSIBILITY_OVERLAY window. An enabled accessibility
 * service may add that type without the "Display over other apps" grant, so this
 * is the only special permission the app asks for.
 */
class KeyWatcherService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var bubble: BubbleView? = null
    private var keyboardVisible = false
    private var pending: Runnable? = null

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
        DictationBus.listener = { state -> bubble?.state = state }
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
        if (!settings.bubbleKeyboardOnly) return
        pending?.let { handler.removeCallbacks(it) }
        val action = Runnable {
            if (keyboardVisible) showBubble() else hideBubble()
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
        hideBubble()
        DictationBus.listener = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Settings > Test bubble: draw it now, without waiting for the keyboard. */
    fun showBubbleNow() {
        showBubble()
    }

    private fun showBubble() {
        if (bubble != null) return
        val settings = Settings.load(this)
        if (!settings.bubbleEnabled) {
            Log.i(TAG, "bubble disabled in settings")
            return
        }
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
        Log.i(TAG, "bubble added")
    }

    private fun hideBubble() {
        val view = bubble ?: return
        bubble = null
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

    fun insert(text: String, mode: String): String = Inserter.insert(text, this, this, mode)

    companion object {
        private const val TAG = "KeyWatcherService"

        @Volatile var instance: KeyWatcherService? = null
            private set
    }
}
