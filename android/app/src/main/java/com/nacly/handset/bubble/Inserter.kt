package com.nacly.handset.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nacly.handset.INSERT_ACCESSIBILITY

/**
 * Puts finished text into the field that has focus.
 *
 * Android has no cross-app typing API outside an IME, so the options are an
 * accessibility action on the focused node, or the clipboard.
 *
 * An empty field gets ACTION_SET_TEXT: no read of its contents, no clipboard
 * touched. A field that already holds text gets ACTION_PASTE, which inserts at
 * the cursor and leaves the rest of the field alone. That matters because some
 * apps (Signal) report their placeholder hint as the node's text, and a rewrite
 * would type the hint in front of the transcript. ACTION_SET_TEXT stays as the
 * fallback for a field that refuses paste, and the clipboard is the last resort.
 */
object Inserter {
    private const val TAG = "Inserter"

    /** @return "field", "paste" or "clipboard" - what actually happened. */
    fun insert(text: String, service: KeyWatcherService, context: Context, mode: String): String {
        if (text.isEmpty()) return "none"
        val root = service.rootInActiveWindow
        val node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root?.takeIf { it.isEditable }
        if (mode == INSERT_ACCESSIBILITY && node != null && node.isEditable) {
            val existing = existingText(node)
            if (existing.isEmpty()) {
                if (setText(node, text)) {
                    Log.i(TAG, "field via ACTION_SET_TEXT")
                    return "field"
                }
            } else {
                if (paste(node, context, text)) {
                    Log.i(TAG, "field via ACTION_PASTE (had ${existing.length} chars)")
                    return "paste"
                }
                if (setText(node, appendTo(existing, text))) {
                    Log.i(TAG, "field via ACTION_SET_TEXT (had ${existing.length} chars)")
                    return "field"
                }
            }
        }
        copyToClipboard(context, text)
        Log.i(TAG, "clipboard mode=$mode editable=${node?.isEditable}")
        return "clipboard"
    }

    /**
     * The field's real text.
     *
     * Empty when the box is empty. Signal and some other apps hand back their
     * placeholder hint as node.text, which is not content: a rewrite would put
     * "Signal message" in front of whatever was said.
     */
    private fun existingText(node: AccessibilityNodeInfo): String {
        val raw = runCatching { node.text?.toString() }.getOrNull().orEmpty()
        if (raw.isEmpty()) return ""
        val hint = runCatching { node.hintText?.toString() }.getOrNull()
        if (hint != null && raw == hint) return ""
        return raw
    }

    private fun appendTo(existing: String, text: String): String = buildString {
        append(existing)
        if (!existing.last().isWhitespace()) append(' ')
        append(text)
    }

    private fun setText(node: AccessibilityNodeInfo, combined: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, combined.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, combined.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        return true
    }

    /**
     * Inserts at the cursor through the clipboard. The user's clip comes back
     * shortly after, unless this Android build will not let a background service
     * read it (Android 10+), in which case the transcript stays on the clipboard.
     */
    private fun paste(node: AccessibilityNodeInfo, context: Context, text: String): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
        val previous = runCatching { manager.primaryClip }.getOrNull()
        runCatching { manager.setPrimaryClip(ClipData.newPlainText("Confide", text)) }
            .onFailure { return false }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (previous != null) {
            val restore = Runnable { runCatching { manager.setPrimaryClip(previous) } }
            if (ok) {
                // Long enough for the app to read the clipboard on its own thread.
                Handler(Looper.getMainLooper()).postDelayed(restore, 800)
            } else {
                restore.run()
            }
        }
        return ok
    }

    fun copyToClipboard(context: Context, text: String) {
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Confide", text))
    }
}
