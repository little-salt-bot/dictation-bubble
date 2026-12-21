package com.nacly.handset.bubble

import android.content.Intent
import android.util.Log
import com.nacly.handset.Settings
import android.view.ViewGroup
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout

/**
 * Dictation-only keyboard.
 *
 * It exists for one reason: an IME gets an InputConnection, and
 * InputConnection.commitText() puts text at the cursor of any field. That needs no
 * clipboard and no read of the field, so it sidesteps both limits of the
 * accessibility path (ACTION_SET_TEXT replaces the whole field, ACTION_PASTE needs
 * the clipboard).
 *
 * The panel is one bar: the mic toggle, a status line, and buttons for space,
 * backspace, enter and hide. The bubble and the Quick Settings tile still work while
 * this keyboard is on screen; their text comes through this service too.
 */
class ConfideImeService : InputMethodService() {

    private var micButton: Button? = null
    /** Which view is built: true is the bar, false is the zero-height view. */
    private var barShown: Boolean? = null
    @Volatile private var showing = false

    private val busListener: (BubbleState) -> Unit = { state -> render(state) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        DictationBus.observe(busListener)
    }

    override fun onDestroy() {
        DictationBus.forget(busListener)
        showing = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val show = Settings.load(this).imeBar
        barShown = show
        return buildView(show)
    }

    /** The bar, or a zero-height view when the bar is off. */
    private fun buildView(show: Boolean): View {
        if (!show) {
            // Nothing drawn: this keyboard is still the current input method, so
            // commitText still lands at the cursor, but the screen keeps its height.
            Log.i(TAG, "input view hidden, bar off")
            micButton = null
            return View(this).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                )
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
            }
        }
        Log.i(TAG, "input view shown, bar on")
        val density = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
        }
        micButton = Button(this).apply {
            text = "Dictate"
            isAllCaps = false
            textSize = 15f
            setOnClickListener { toggle() }
        }
        bar.addView(micButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(key("Space") { commitRaw(" ") })
        bar.addView(key("Del") { deleteBack() })
        bar.addView(key("Enter") { enter() })
        bar.addView(key("Hide") { requestHideSelf(0) })
        render(DictationBus.state)
        return bar
    }

    /** A compact key: Android pads a button to a 48 dp minimum, which crowds the bar. */
    private fun key(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            minimumWidth = 0
            minWidth = 0
            setPadding(
                (10 * resources.displayMetrics.density).toInt(),
                0,
                (10 * resources.displayMetrics.density).toInt(),
                0,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { onClick() }
        }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        instance = this
        showing = true
        // The bar switch can flip while this keyboard is cached: the view is built
        // once, so rebuild it when it no longer matches the setting.
        val show = Settings.load(this).imeBar
        if (barShown != show) {
            barShown = show
            setInputView(buildView(show))
        }
        render(DictationBus.state)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        showing = false
        super.onFinishInputView(finishingInput)
    }

    private fun render(state: BubbleState) {
        micButton?.text = when (state) {
            BubbleState.Idle -> "Dictate"
            BubbleState.Recording -> "Stop — listening"
            BubbleState.Busy -> "Transcribing..."
        }
    }

    private fun toggle() {
        val intent = Intent(this, DictationService::class.java).setAction(DictationService.ACTION_TOGGLE)
        runCatching { startForegroundService(intent) }.onFailure {
            // Same fallback the bubble uses: Android 15 may refuse a microphone
            // foreground start from a background window.
            startActivity(
                Intent(this, GateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Puts the transcript in the field at the cursor. @return false when there is no field. */
    fun commit(text: String): Boolean {
        val connection = currentInputConnection ?: return false
        connection.commitText(text, 1)
        return true
    }

    private fun commitRaw(text: String) {
        currentInputConnection?.commitText(text, 1)
    }

    private fun deleteBack() {
        currentInputConnection?.deleteSurroundingText(1, 0)
    }

    private fun enter() {
        val connection = currentInputConnection ?: return
        val options = currentInputEditorInfo?.imeOptions ?: 0
        val action = options and EditorInfo.IME_MASK_ACTION
        val noAction = (options or EditorInfo.IME_FLAG_NO_ENTER_ACTION) == options
        if (action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED &&
            !noAction
        ) {
            connection.performEditorAction(action)
        } else {
            connection.commitText("\n", 1)
        }
    }

    companion object {
        private const val TAG = "ConfideIme"

        @Volatile var instance: ConfideImeService? = null
            private set

        /** The keyboard that is on screen right now, or null. */
        val active: ConfideImeService? get() = instance?.takeIf { it.showing }

        /** Why [active] is null, for the delivery log. */
        val whyInactive: String
            get() = when {
                instance == null -> "no instance"
                !instance!!.showing -> "instance, view not showing"
                else -> "active"
            }
    }
}
