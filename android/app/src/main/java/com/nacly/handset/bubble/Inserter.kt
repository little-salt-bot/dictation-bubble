package com.nacly.handset.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nacly.handset.INSERT_CLIPBOARD

/**
 * Puts finished text into the field that has focus, or on the clipboard. Never both.
 *
 * One path only: set the clipboard to the transcript and run ACTION_PASTE on the focused
 * field. ACTION_PASTE inserts at the cursor, so it works mid-sentence, and it never
 * reads the field, so a placeholder ("Message", "Type a message") can never end up in
 * front of the text. Deciding per app between typing and pasting made the same take
 * behave differently in different apps; this always pastes.
 *
 * ACTION_SET_TEXT is the only other way, and it replaces the whole field: it needs the
 * field's text, and apps disagree about what a placeholder looks like. It is not used.
 *
 * The clipboard cannot be read back on Android 10+ from a background service, so the
 * transcript stays on it. That is the price of pasting and the settings say so.
 */
object Inserter {
    private const val TAG = "Inserter"

    /** @return "field", "clipboard" or "none" when there was nowhere to type. */
    fun insert(
        text: String,
        service: KeyWatcherService,
        context: Context,
        mode: String,
        clearAfterPaste: Boolean = false,
    ): String {
        if (text.isEmpty()) return "none"
        if (mode == INSERT_CLIPBOARD) {
            copyToClipboard(context, text)
            Log.i(TAG, "clipboard mode")
            return "clipboard"
        }
        val root = service.rootInActiveWindow
        val node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root?.takeIf { it.isEditable }
        if (node == null || !node.isEditable) {
            Log.i(TAG, "no editable field in focus")
            return "none"
        }
        if (pasteAtCursor(node, context, text, clearAfterPaste)) {
            Log.i(TAG, "pasted at the cursor${if (clearAfterPaste) ", clipboard clears after" else ""}")
            return "field"
        }
        // The field refused the paste action. Copy so the take is not lost.
        Log.i(TAG, "field refused ACTION_PASTE, copied instead")
        copyToClipboard(context, text)
        return "clipboard"
    }

    /**
     * Sets the clipboard to the transcript and runs ACTION_PASTE, which inserts at the
     * cursor and does not care what the field already holds.
     */
    private fun pasteAtCursor(
        node: AccessibilityNodeInfo,
        context: Context,
        text: String,
        clearAfterPaste: Boolean,
    ): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
        // Android 10+ denies clipboard reads to a service with no focus, so this is
        // normally null. The transcript then stays on the clipboard after the paste.
        val previous = runCatching { manager.primaryClip }.getOrNull()
        runCatching { manager.setPrimaryClip(ClipData.newPlainText("Confide", text)) }
            .onFailure { return false }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (ok) {
            // Long enough for the app to read the clipboard on its own thread.
            Handler(Looper.getMainLooper()).postDelayed({
                if (clearAfterPaste) {
                    runCatching { clear(manager) }
                        .onSuccess { Log.i(TAG, "clipboard cleared after paste") }
                        .onFailure { Log.e(TAG, "clipboard clear failed: ${it.message}") }
                } else if (previous != null) {
                    runCatching { manager.setPrimaryClip(previous) }
                }
            }, 800)
        }
        return ok
    }

    /** Empties the clipboard. Android 13+ has a real call for it; older releases get an empty clip. */
    private fun clear(manager: ClipboardManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.clearPrimaryClip()
        } else {
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    fun copyToClipboard(context: Context, text: String) {
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Confide", text))
    }
}
