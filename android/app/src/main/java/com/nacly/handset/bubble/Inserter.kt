package com.nacly.handset.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nacly.handset.INSERT_ACCESSIBILITY

/**
 * Puts finished text into the field that has focus.
 *
 * Android has no cross-app typing API outside an IME, so the options are an
 * accessibility action on the focused node, or the clipboard. ACTION_SET_TEXT
 * keeps the cursor where it has to be; a field that refuses it gets a paste
 * action, and anything that refuses both gets the clipboard.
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
            if (setText(node, text)) {
                Log.i(TAG, "field via ACTION_SET_TEXT")
                return "field"
            }
            copyToClipboard(context, text)
            if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                Log.i(TAG, "field via ACTION_PASTE")
                return "paste"
            }
        }
        copyToClipboard(context, text)
        Log.i(TAG, "clipboard mode=$mode editable=${node?.isEditable}")
        return "clipboard"
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val existing = node.text?.toString().orEmpty()
        val combined = buildString {
            append(existing)
            if (existing.isNotEmpty() && !existing.last().isWhitespace()) append(' ')
            append(text)
        }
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

    fun copyToClipboard(context: Context, text: String) {
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Dictation", text))
    }
}
